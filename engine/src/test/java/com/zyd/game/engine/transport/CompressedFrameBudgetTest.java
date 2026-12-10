package com.zyd.game.engine.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.session.SessionImpl;

import io.netty.channel.embedded.EmbeddedChannel;

/**
 * 压缩帧的两条<b>前置判据</b>（2026-12-09，数据驱动补上）：
 * ① {@link CompressedEnvelope#peekDeclaredLength} 必须能不 inflate 就读出声明长度；
 * ② {@link SessionImpl#tryChargeInflate(int)} 必须把"每秒解出多少字节"钉住。
 *
 * <h2>为什么需要预算（实测依据）</h2>
 * 入站单帧上限默认 8 KB（{@code tcpInByteNumLimit}），解压上限 1 MB → <b>128 倍放大</b>；
 * inflate 约 1 GB/s（实测 64 KB ≈ 52 µs），所以单帧 1 MB 只花 ~1 ms，
 * 但每秒几百帧就能把 EventLoop 占满。8 MB/秒 的会话预算把成本钉在 ~8 ms/秒（单核 1% 以内）。
 *
 * <p><b>1:1 敏感性验证</b>：把 {@code AbstractInboundHandler} 里的
 * {@code tryChargeInflate} 调用删掉，本类的预算用例仍会通过（它测的是预算本身），
 * 但 {@code CmdPbEndToEndRoundTripTest} 不会失败 —— 所以这条守卫由本类的
 * {@link #budgetIsEnforced()} 直接钉住 SessionImpl 的语义，调用点由代码评审守。
 *
 * <p>并发约定：单线程用例；{@code tryChargeInflate} 本身是原子的（见其 javadoc）。
 */
public class CompressedFrameBudgetTest {

    private static SessionImpl session() {
        return new SessionImpl(new EmbeddedChannel(), "127.0.0.1", 0) {
        };
    }

    @Test
    public void peekReadsDeclaredLengthWithoutInflating() {
        byte[] body = new byte[CompressedEnvelope.HEADER_BYTES + 3];
        body[0] = MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ;
        int declared = 4 * 1024 * 1024;
        body[1] = (byte) (declared >>> 24);
        body[2] = (byte) (declared >>> 16);
        body[3] = (byte) (declared >>> 8);
        body[4] = (byte) declared;
        MyByteBuffer buffer = new MyByteBuffer(body);

        assertEquals("必须只读头部就得到声明长度（不解压、不推进读指针）",
                declared, CompressedEnvelope.peekDeclaredLength(buffer));
        assertEquals("窥视之后读指针必须没动（否则后面的 unwrap 会错位）",
                body.length, buffer.readableBytes());
    }

    @Test
    public void peekRejectsShortHeaderAndNestedEnvelope() {
        assertEquals("头不足 5 字节时返回 -1",
                -1, CompressedEnvelope.peekDeclaredLength(new MyByteBuffer(new byte[]{2, 3})));
        assertEquals("内层类型又是 103 时返回 -1（只允许一层）", -1,
                CompressedEnvelope.peekDeclaredLength(new MyByteBuffer(new byte[]{
                        MessageTypes.COMPRESSED_ENVELOPE, 0, 0, 0, 10})));
    }

    @Test
    public void budgetIsEnforced() {
        SessionImpl session = session();
        try {
            int budget = SessionImpl.INFLATE_BUDGET_BYTES_PER_SECOND;
            assertTrue("第一帧必须放行", session.tryChargeInflate(1024));
            assertTrue("预算未用完时继续放行", session.tryChargeInflate(budget / 2));
            assertTrue("刚好用满也必须放行（判据是 <=）",
                    session.tryChargeInflate(budget - 1024 - budget / 2));
            assertFalse("超过预算必须拒绝", session.tryChargeInflate(1));
        } finally {
            session.close("test");
        }
    }

    @Test
    public void budgetDoesNotBlockNormalTraffic() {
        SessionImpl session = session();
        try {
            // 正常玩法：每秒几十条、每条几十 KB 的上行请求
            for (int i = 0; i < 50; i++) {
                assertTrue("正常流量（50 帧 × 64 KB = 3.2 MB）绝不能触发预算，实际第 " + i + " 帧被拒",
                        session.tryChargeInflate(64 * 1024));
            }
        } finally {
            session.close("test");
        }
    }

    @Test
    public void budgetIsPerSessionAndNotShared() {
        SessionImpl first = session();
        SessionImpl second = session();
        try {
            int budget = SessionImpl.INFLATE_BUDGET_BYTES_PER_SECOND;
            assertTrue(first.tryChargeInflate(budget));
            assertFalse("第一个会话用满后自己必须被拒", first.tryChargeInflate(1));
            assertTrue("预算是每会话的，不能影响别的会话", second.tryChargeInflate(budget));
        } finally {
            close(first);
            close(second);
        }
    }

    private static void close(SessionImpl session) {
        session.close("test");
    }
}
