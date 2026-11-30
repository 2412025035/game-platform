package com.zyd.game.windowbench.tools;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.nio.file.Path;
import java.util.List;

import org.junit.Test;

import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool.ProtobufMappingType;
import com.zyd.game.protobuf.support.ProtobufMessage;
import com.zyd.game.windowbench.client.PbCodec;

/**
 * {@link OwnEngineBroadcastProtocol} 的<b>纯逻辑</b>用例（不起引擎、不绑端口）。
 *
 * <h2>它守的是什么</h2>
 * <ul>
 *   <li><b>测试样例真的能被映射池认出来</b>：三个 cmd 的请求/响应类名都要查得到。
 *       少一条的表现是"订阅/推帧/补帧其中一个永远超时"，而两侧都不报错
 *       （引擎只打一条 {@code NOT EXIST cmd2Msg mapping} 的 WARN）。</li>
 *   <li><b>帧体三个字段的读写是双射</b>：{@code seq} / {@code sentAtNanos} / {@code payloadBytes}
 *       编进去再解出来必须相等。{@code sentAtNanos} 用 {@code int64} 而不是 {@code int32} ——
 *       {@code System.nanoTime()} 的值远超 2^31，用 int32 会<b>静默截断</b>，
 *       于是"帧延迟"变成几百万微秒（看起来像"服务端卡了 3 秒"）。</li>
 *   <li><b>两种语义的解析是 fail-loud</b>：未知取值必须抛并列出可选值，
 *       不能静默回落（回落会让"想测帧同步"变成"其实在测状态同步"）。</li>
 * </ul>
 *
 * <p>
 * <b>为什么这条用例值得单独存在</b>：测试样例是"自建"的（不是真实产物），
 * 它的描述符与映射是手写的 —— 写错一个字段类型或漏一条映射，编译器不会管，
 * 运行时只表现为"某条路永远不通"。
 */
public class OwnEngineBroadcastProtocolTest {

    /** 测试样例写进临时目录后，用一个真实的 {@link PbCodec} 加载（与运行时完全同一条路）。 */
    private static PbCodec loadFixture() throws Exception {
        Path dir = java.nio.file.Files.createTempDirectory("bench-broadcast-fixture");
        OwnEngineBroadcastProtocol.writeFixture(dir);
        return PbCodec.load(dir, dir, OwnEngineBroadcastProtocol.SUBSCRIBE_CMD);
    }

    /** 三个 cmd 的请求/响应类名都必须能被映射池查出来。 */
    @Test
    public void allThreeCmdsAreMapped() throws Exception {
        loadFixture();
        ProtobufMappingPool pool = ProtobufMappingPool.instance;

        assertEquals("订阅的请求类", OwnEngineBroadcastProtocol.SUBSCRIBE_REQUEST_CLASS,
                pool.getMsgClsName(ProtobufMappingType.REQUEST, OwnEngineBroadcastProtocol.SUBSCRIBE_CMD));
        assertEquals("订阅的响应类", OwnEngineBroadcastProtocol.SUBSCRIBE_ACK_CLASS,
                pool.getMsgClsName(ProtobufMappingType.RESPONSE, OwnEngineBroadcastProtocol.SUBSCRIBE_CMD));
        assertEquals("推帧的响应类（服务端 → 客户端）", OwnEngineBroadcastProtocol.FRAME_CLASS,
                pool.getMsgClsName(ProtobufMappingType.RESPONSE, OwnEngineBroadcastProtocol.FRAME_CMD));
        assertEquals("补帧的请求类", OwnEngineBroadcastProtocol.NACK_REQUEST_CLASS,
                pool.getMsgClsName(ProtobufMappingType.REQUEST, OwnEngineBroadcastProtocol.NACK_CMD));
        assertEquals("补帧的响应类", OwnEngineBroadcastProtocol.NACK_ACK_CLASS,
                pool.getMsgClsName(ProtobufMappingType.RESPONSE, OwnEngineBroadcastProtocol.NACK_CMD));
    }

    /**
     * 帧体的三个字段必须<b>双射</b>，尤其是 {@code sentAtNanos}（int64）。
     * <p>
     * 用一个大到超过 {@code Integer.MAX_VALUE} 的值当时间戳：字段类型写成 int32 时它会截断，
     * 这条断言就会失败 —— 那正是"帧延迟变成几百万微秒"的根因。
     */
    @Test
    public void frameFieldsRoundTripIncludingALargeTimestamp() throws Exception {
        PbCodec codec = loadFixture();
        long seq = 4_294_967_296L;                  // > 2^32，比 int32 的表示范围大一个数量级
        long sentAtNanos = System.nanoTime();       // 真实取值就在 1e15 量级

        ProtobufMessage frame = ProtobufMessage.create(OwnEngineBroadcastProtocol.FRAME_CLASS);
        frame.putLong(OwnEngineBroadcastProtocol.FIELD_SEQ, seq);
        frame.putLong(OwnEngineBroadcastProtocol.FIELD_SENT_AT_NANOS, sentAtNanos);
        frame.putInt(OwnEngineBroadcastProtocol.FIELD_PAYLOAD_BYTES, 32);
        frame.putString(OwnEngineBroadcastProtocol.FIELD_FILLER, "abc");

        Message decoded = codec.decodeResponse(OwnEngineBroadcastProtocol.FRAME_CMD, codec.encode(frame));

        assertEquals("seq 必须是 int64", seq, decoded.getLong(OwnEngineBroadcastProtocol.FIELD_SEQ));
        assertEquals("sentAtNanos 必须是 int64（int32 会静默截断 → 帧延迟变成几百万微秒）",
                sentAtNanos, decoded.getLong(OwnEngineBroadcastProtocol.FIELD_SENT_AT_NANOS));
        assertEquals(32, decoded.getInt(OwnEngineBroadcastProtocol.FIELD_PAYLOAD_BYTES));
        assertEquals("abc", decoded.getString(OwnEngineBroadcastProtocol.FIELD_FILLER));
    }

    /** 订阅请求与补帧请求的字段也必须双射（它们是客户端发、服务端读的那两个方向）。 */
    @Test
    public void subscribeAndNackRequestsRoundTrip() throws Exception {
        PbCodec codec = loadFixture();

        ProtobufMessage subscribe = codec.newRequest(OwnEngineBroadcastProtocol.SUBSCRIBE_CMD);
        subscribe.putInt(OwnEngineBroadcastProtocol.FIELD_FRAME_RATE_HZ, 50);
        subscribe.putInt(OwnEngineBroadcastProtocol.FIELD_PAYLOAD_BYTES, 64);
        Message decodedSubscribe = codec.decodeRequest(OwnEngineBroadcastProtocol.SUBSCRIBE_CMD,
                codec.encode(subscribe));
        assertEquals(50, decodedSubscribe.getInt(OwnEngineBroadcastProtocol.FIELD_FRAME_RATE_HZ));
        assertEquals(64, decodedSubscribe.getInt(OwnEngineBroadcastProtocol.FIELD_PAYLOAD_BYTES));

        ProtobufMessage nack = codec.newRequest(OwnEngineBroadcastProtocol.NACK_CMD);
        nack.putLong(OwnEngineBroadcastProtocol.FIELD_FROM_SEQ, 10L);
        nack.putLong(OwnEngineBroadcastProtocol.FIELD_TO_SEQ, 20L);
        Message decodedNack = codec.decodeRequest(OwnEngineBroadcastProtocol.NACK_CMD,
                codec.encode(nack));
        assertEquals(10L, decodedNack.getLong(OwnEngineBroadcastProtocol.FIELD_FROM_SEQ));
        assertEquals(20L, decodedNack.getLong(OwnEngineBroadcastProtocol.FIELD_TO_SEQ));
    }

    /** 填充串按目标字节数生成；{@code <=0} 是空串（"不要填充"是合法取值，不是错误）。 */
    @Test
    public void fillerHonoursTheRequestedSize() {
        assertEquals("", OwnEngineBroadcastProtocol.filler(0));
        assertEquals("", OwnEngineBroadcastProtocol.filler(-5));
        assertEquals(64, OwnEngineBroadcastProtocol.filler(64).length());
        assertEquals(1400, OwnEngineBroadcastProtocol.filler(1400).length());
    }

    /** 语义解析：两个已知取值都对，未知取值必须抛并列出可选值（不静默回落）。 */
    @Test
    public void semanticsParsingIsFailLoud() {
        assertEquals(OwnEngineBroadcastProtocol.Semantics.STATE,
                OwnEngineBroadcastProtocol.Semantics.of("state"));
        assertEquals(OwnEngineBroadcastProtocol.Semantics.FRAME,
                OwnEngineBroadcastProtocol.Semantics.of("frame"));
        try {
            OwnEngineBroadcastProtocol.Semantics.of("reliable");
            fail("未知语义必须抛：静默回落会让「想测帧同步」变成「其实在测状态同步」");
        } catch (IllegalArgumentException e) {
            assertTrue("异常消息必须列出可选值，实际：" + e.getMessage(),
                    e.getMessage().contains("state") && e.getMessage().contains("frame"));
            assertTrue("异常消息必须带上收到的值，实际：" + e.getMessage(),
                    e.getMessage().contains("reliable"));
        }
    }

    /** 三个 cmd 互不相同，且与泳道/认领测试样例不冲突（否则两套测试样例会互相覆盖映射）。 */
    @Test
    public void cmdsDoNotCollideWithTheOtherFixtures() {
        List<String> cmds = List.of(OwnEngineBroadcastProtocol.SUBSCRIBE_CMD,
                OwnEngineBroadcastProtocol.FRAME_CMD, OwnEngineBroadcastProtocol.NACK_CMD);
        assertEquals("三个 cmd 必须互不相同", 3, cmds.stream().distinct().count());
        assertNotNull(OwnEngineLaneProtocol.CMD);
        assertNotNull(OwnEngineClaimProtocol.CMD);
        for (String cmd : cmds) {
            assertTrue("广播的 cmd " + cmd + " 与泳道夹具的 " + OwnEngineLaneProtocol.CMD + " 冲突",
                    !cmd.equals(OwnEngineLaneProtocol.CMD));
            assertTrue("广播的 cmd " + cmd + " 与认领夹具的 " + OwnEngineClaimProtocol.CMD + " 冲突",
                    !cmd.equals(OwnEngineClaimProtocol.CMD));
        }
    }
}
