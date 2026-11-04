package com.zyd.game.engine.transport.udp;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;

import org.junit.Test;

import com.zyd.game.engine.api.constants.ConfigConst;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry.ClaimResult;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * {@link UdpClaimProtocol} 的<b>纯逻辑</b>用例：帧形状、结果码映射、与
 * {@link UdpClaimRegistry} 的往返。
 *
 * <h2>为什么必须单独一条（而不是只靠端到端用例）</h2>
 * 认领帧的形状是<b>两侧各自实现</b>的契约：客户端按
 * {@code [4字节长度][101][1字节版本][16字节 token]} 组帧，服务端按偏移取字段。
 * 漂移的表现是"客户端一直收不到应答"或"永远是 BAD_TOKEN"，而<b>两边都不报错</b> ——
 * 端到端用例能发现它，但报出来的是"超时"，指不到是<b>哪个偏移</b>错了。
 * 这里把每个偏移、每条边界单独钉住，失败信息就能直接说出是哪里。
 *
 * <h2>覆盖范围</h2>
 * <ul>
 *   <li><b>覆盖</b>：{@link UdpClaimProtocol#isClaimType}（101/102/-1）；
 *       {@link UdpClaimProtocol#isClaimFrame} 的长度与类型两条边界；
 *       {@code versionOf} / {@code tokenOf} 的偏移；{@code tokenOf} 与
 *       {@link UdpClaimRegistry#issue} 的<b>往返</b>（这条守"两侧不一致 → 永远 BAD_TOKEN"）；
 *       结果码映射（含 {@code BAD_VERSION}）；应答恰好 6 字节且小于认领帧。</li>
 *   <li><b>不覆盖</b>：真实网络往返、会话状态变化（由
 *       {@code UdpTransportRoundTripTest} 覆盖）。</li>
 * </ul>
 *
 * <h2>敏感性验证（1:1，实测）</h2>
 * <ul>
 * <li>{@code tokenOf} 的偏移从 {@code +2} 改成 {@code +1} →
 * {@link #tokenOfAndTheRegistryAgreeOnTheSameBytes()} 失败；</li>
 * <li>{@code isClaimFrame} 去掉长度判断 → {@link #isClaimFrameRequiresTheExactLength()} 失败；</li>
 * <li>{@code resultCode} 里 {@code BAD_VERSION} 改成与 {@code BAD_TOKEN} 同值 →
 * {@link #resultCodesAreDistinctAndMatchTheWireContract()} 失败。</li>
 * </ul>
 */
public class UdpClaimProtocolTest {

    /**
     * 结果码是<b>线上契约</b>，所以这里写死数字。
     * <p>
     * 不调 {@link UdpClaimProtocol#resultCode} 来对比：那样"映射被改错"时断言会跟着一起错
     * （断言与实现同源 = 测不到）。老客户端按这些数字区分"重新申请"与"客户端有 bug"。
     */
    private static final byte CODE_OK = 0;

    private static final byte CODE_BAD_TOKEN = 1;

    private static final byte CODE_EXPIRED = 2;

    private static final byte CODE_ALREADY_USED = 3;

    private static final byte CODE_BAD_VERSION = 4;

    @Test
    public void isClaimTypeAcceptsBothClaimTypesAndNothingElse() {
        assertTrue("101（UDP_CLAIM）必须走认领路径", UdpClaimProtocol.isClaimType(MessageTypes.UDP_CLAIM));
        assertTrue("102（UDP_CLAIM_ACK）也必须走认领路径 —— 否则它会落到处理器表上抛异常并关掉会话",
                UdpClaimProtocol.isClaimType(MessageTypes.UDP_CLAIM_ACK));
        assertFalse("心跳不是认领类", UdpClaimProtocol.isClaimType(MessageTypes.PING_PONG));
        assertFalse("数据报太短（窥探不到类型，返回 -1）不是认领类",
                UdpClaimProtocol.isClaimType((byte) -1));
        assertFalse("100（BENCH_MARK，内部段里的另一个值）不是认领类",
                UdpClaimProtocol.isClaimType(MessageTypes.BENCH_MARK));
    }

    @Test
    public void isClaimFrameRequiresTheExactLength() {
        ByteBuf exact = claimFrame(UdpClaimProtocol.VERSION, new byte[16]);
        ByteBuf oneShort = exact.copy(0, UdpClaimRegistry.CLAIM_FRAME_BYTES - 1);
        ByteBuf oneLong = Unpooled.buffer(UdpClaimRegistry.CLAIM_FRAME_BYTES + 1);
        oneLong.writeBytes(exact, 0, UdpClaimRegistry.CLAIM_FRAME_BYTES);
        oneLong.writeByte(0);
        try {
            assertTrue("正好 " + UdpClaimRegistry.CLAIM_FRAME_BYTES + " 字节的 101 帧必须被认出来",
                    UdpClaimProtocol.isClaimFrame(exact));
            assertFalse("少 1 字节就不是认领帧", UdpClaimProtocol.isClaimFrame(oneShort));
            assertFalse("多 1 字节也不是认领帧：判据是「独占一个数据报」，多一个字节就说明它不是那个形状",
                    UdpClaimProtocol.isClaimFrame(oneLong));
        } finally {
            oneLong.release();
            oneShort.release();
            exact.release();
        }
    }

    @Test
    public void isClaimFrameRequiresTheClaimType() {
        ByteBuf wrongType = claimFrame(UdpClaimProtocol.VERSION, new byte[16]);
        wrongType.setByte(ConfigConst.MESSAGE_BYTE_NUM_SIZE, MessageTypes.UDP_CLAIM_ACK);
        assertFalse("长度对但类型是 102 → 不是认领帧（客户端发 102 是协议错误）",
                UdpClaimProtocol.isClaimFrame(wrongType));

        ByteBuf pingType = claimFrame(UdpClaimProtocol.VERSION, new byte[16]);
        pingType.setByte(ConfigConst.MESSAGE_BYTE_NUM_SIZE, MessageTypes.PING_PONG);
        assertFalse("长度对但类型是心跳 → 不是认领帧", UdpClaimProtocol.isClaimFrame(pingType));
    }

    /** 版本与 token 的偏移：一个字节错位就会让"版本永远不对"或"token 永远查不到"。 */
    @Test
    public void versionAndTokenAreReadFromTheDocumentedOffsets() {
        byte[] token = new byte[UdpClaimRegistry.TOKEN_BYTES];
        for (int i = 0; i < token.length; i++) {
            token[i] = (byte) (0x40 + i);
        }
        ByteBuf content = claimFrame((byte) 7, token);
        try {
            assertEquals("版本在第 5 字节（4 字节长度前缀 + 1 字节类型之后）", 7,
                    UdpClaimProtocol.versionOf(content));
            assertTrue("token 必须是第 6..21 字节（少取/多取一个字节都会让登记表查不到）",
                    Arrays.equals(token, UdpClaimProtocol.tokenOf(content)));
        } finally {
            content.release();
        }
    }

    /**
     * <b>两侧一致性</b>：{@link UdpClaimRegistry#issue} 发出来的 16 字节，按
     * {@link UdpClaimProtocol#tokenOf} 取出来之后必须能被 {@link UdpClaimRegistry#claim} 认出来。
     * <p>
     * 这条守的是"偏移写错"这类缺陷 —— 它的症状是<b>永远 BAD_TOKEN</b>，
     * 而两端看起来完全一致（同一个数组、同一份十六进制），最容易去查编码或网络。
     */
    @Test
    public void tokenOfAndTheRegistryAgreeOnTheSameBytes() {
        UdpClaimRegistry registry = new UdpClaimRegistry(5000);
        byte[] issued = registry.issue(new ProbeSessionIdentifier(42));

        ByteBuf content = claimFrame(UdpClaimProtocol.VERSION, issued);
        byte[] readBack = UdpClaimProtocol.tokenOf(content);

        assertTrue("从帧里读出来的字节必须与签发的一模一样", Arrays.equals(issued, readBack));
        UdpClaimRegistry.Claim claim = registry.claim(readBack);
        assertTrue("往返之后必须认领成功，实际=" + claim.result(), claim.ok());
        assertEquals("归属必须还是签发时绑的那条会话", Integer.valueOf(42),
                claim.reliableSession().getSessionIdKey());
    }

    @Test
    public void ackFrameIsSixBytesAndCarriesTheResultCode() {
        for (ClaimResult result : ClaimResult.values()) {
            ByteBuf ack = UdpClaimProtocol.ackFrame(result);
            try {
                assertEquals("应答必须正好 " + UdpClaimProtocol.ACK_FRAME_BYTES + " 字节",
                        UdpClaimProtocol.ACK_FRAME_BYTES, ack.readableBytes());
                assertEquals("应答的长度前缀 = 类型(1) + 结果码(1)",
                        2, ack.getInt(0));
                assertEquals("应答的类型必须是 UDP_CLAIM_ACK",
                        MessageTypes.UDP_CLAIM_ACK, ack.getByte(4));
                assertEquals("结果码必须与 " + result + " 对应", expectedCode(result), ack.getByte(5));
            } finally {
                ack.release();
            }
        }
    }

    /**
     * 应答必须<b>严格小于</b>认领帧（负放大）。
     * <p>
     * 反过来（应答更大）这里就成了反射放大器：伪造源地址的人发一个 22 字节的认领帧
     * 就能让服务端回一个更大的包，放大系数 &gt; 1。
     */
    @Test
    public void ackIsStrictlySmallerThanTheClaimFrame() {
        assertTrue("应答 " + UdpClaimProtocol.ACK_FRAME_BYTES + " 字节必须小于认领帧 "
                        + UdpClaimRegistry.CLAIM_FRAME_BYTES + " 字节（否则是反射放大器）",
                UdpClaimProtocol.ACK_FRAME_BYTES < UdpClaimRegistry.CLAIM_FRAME_BYTES);
    }

    /**
     * 结果码两两不同且等于线上契约。
     * <p>
     * "两两不同"这条不是形式主义：把 {@code BAD_VERSION} 写成与 {@code BAD_TOKEN} 同值
     * 会让"版本不对"在客户端那里显示成"票是错的" —— 而客户端按后者去重新申请凭证，
     * 于是永远认领不上（一个值撞车就变成死循环）。
     */
    @Test
    public void resultCodesAreDistinctAndMatchTheWireContract() {
        byte[] codes = new byte[ClaimResult.values().length];
        for (int i = 0; i < ClaimResult.values().length; i++) {
            codes[i] = UdpClaimProtocol.resultCode(ClaimResult.values()[i]);
        }
        for (int i = 0; i < codes.length; i++) {
            for (int j = i + 1; j < codes.length; j++) {
                assertNotEquals("结果码不能撞车：" + ClaimResult.values()[i] + " 与 "
                                + ClaimResult.values()[j] + " 都是 " + codes[i],
                        codes[i], codes[j]);
            }
        }
        assertEquals(CODE_OK, UdpClaimProtocol.resultCode(ClaimResult.OK));
        assertEquals(CODE_BAD_TOKEN, UdpClaimProtocol.resultCode(ClaimResult.BAD_TOKEN));
        assertEquals(CODE_EXPIRED, UdpClaimProtocol.resultCode(ClaimResult.EXPIRED));
        assertEquals(CODE_ALREADY_USED, UdpClaimProtocol.resultCode(ClaimResult.ALREADY_USED));
        assertEquals(CODE_BAD_VERSION, UdpClaimProtocol.resultCode(ClaimResult.BAD_VERSION));
    }

    /** {@link UdpClaimProtocol#VERSION} 是协议契约，客户端照它组帧 —— 改值必须是一次显式决策。 */
    @Test
    public void versionIsOne() {
        assertEquals("当前协议版本是 1；改它要连带改客户端与设计文档（旧客户端会被回 BAD_VERSION）",
                1, UdpClaimProtocol.VERSION);
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    private static byte expectedCode(ClaimResult result) {
        switch (result) {
            case OK:
                return CODE_OK;
            case BAD_TOKEN:
                return CODE_BAD_TOKEN;
            case EXPIRED:
                return CODE_EXPIRED;
            case ALREADY_USED:
                return CODE_ALREADY_USED;
            case BAD_VERSION:
                return CODE_BAD_VERSION;
            default:
                throw new IllegalArgumentException("用例没有为 " + result + " 定预期结果码");
        }
    }

    /**
     * 组一个认领帧（与 {@code UdpTransportRoundTripTest} 里那个同形状）。
     * <p>
     * 这里<b>手写</b>而不是调生产代码里的组帧方法：生产侧只有"读"没有"写"
     * （应答是服务端写的，认领帧是客户端写的、引擎侧不产生它），所以用例就是那个"客户端"。
     */
    private static ByteBuf claimFrame(byte version, byte[] token) {
        if (token.length != UdpClaimRegistry.TOKEN_BYTES) {
            fail("token 必须是 " + UdpClaimRegistry.TOKEN_BYTES + " 字节，实际 " + token.length);
        }
        ByteBuf frame = Unpooled.buffer(UdpClaimRegistry.CLAIM_FRAME_BYTES);
        frame.writeInt(1 + 1 + UdpClaimRegistry.TOKEN_BYTES);
        frame.writeByte(MessageTypes.UDP_CLAIM);
        frame.writeByte(version);
        frame.writeBytes(token);
        return frame;
    }

    /** 最小会话标识：登记表只读 {@code getSessionIdKey()}。 */
    private static final class ProbeSessionIdentifier implements SessionIdentifier {

        private final int sessionIdKey;

        private ProbeSessionIdentifier(int sessionIdKey) {
            this.sessionIdKey = sessionIdKey;
        }

        @Override
        public Integer getSessionIdKey() {
            return sessionIdKey;
        }

        @Override
        public long getRegisterTimeNS() {
            return 0;
        }

        @Override
        public String getIP() {
            return "127.0.0.1";
        }

        @Override
        public boolean identifierEquals(SessionIdentifier other) {
            return other != null && other.getSessionIdKey().equals(sessionIdKey);
        }
    }
}
