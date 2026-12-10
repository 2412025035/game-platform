package com.zyd.game.engine.transport;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.zyd.game.engine.session.SessionImpl;

import io.netty.channel.embedded.EmbeddedChannel;

/**
 * "连续解压失败 → 关会话"的<b>计数语义</b>（2026-12-10）。
 *
 * <h2>为什么不是"失败一次就关"（原 {@code strict} 设计的缺陷）</h2>
 * 一次失败就关会把"偶发单帧损坏"升级成"玩家掉线"。
 *
 * <h2>为什么也不是"永不关"</h2>
 * 客户端系统性 bug 会让<b>每一帧</b>都解不开。只丢帧的表现是"请求永远没响应"——
 * 玩家看到卡住、一直重试，服务端日志只有一串 WARN。关会话至少让客户端重连，
 * 也让运维能从关闭原因（{@code ILLEGAL_REQUEST}）里发现。
 *
 * <h2>"连续"才是关键</h2>
 * 计数在解压<b>成功</b>时清零，所以"每隔一帧坏一次"的客户端永远不会被关 —— 而它本来也能工作。
 *
 * <p><b>1:1 敏感性验证</b>：把 {@code resetDecompressFailures()} 里的
 * {@code set(0)} 删掉（即"累计"而不是"连续"）→ {@link #successResetsTheCounter()} 失败；
 * 把 {@code recordDecompressFailure} 的 {@code incrementAndGet} 改成恒返回 1 →
 * {@link #counterIncrementsPerFailure()} 与 {@link #reachingTheThresholdIsObservable()} 失败。
 *
 * <p>并发约定：单线程用例；计数器是原子的（多个 IO 线程可能同时失败，但同一会话的入站是串行化的）。
 */
public class DecompressFailureCountingTest {

    private static SessionImpl session() {
        return new SessionImpl(new EmbeddedChannel(), "127.0.0.1", 0) {
        };
    }

    @Test
    public void counterIncrementsPerFailure() {
        SessionImpl session = session();
        try {
            assertEquals(1, session.recordDecompressFailure());
            assertEquals(2, session.recordDecompressFailure());
            assertEquals(3, session.recordDecompressFailure());
        } finally {
            session.close("test");
        }
    }

    @Test
    public void successResetsTheCounter() {
        SessionImpl session = session();
        try {
            session.recordDecompressFailure();
            session.recordDecompressFailure();
            session.resetDecompressFailures();
            assertEquals("成功一次必须清零 —— 否则「偶尔坏一帧」的客户端会被累计到阈值、无辜被关",
                    1, session.recordDecompressFailure());
        } finally {
            session.close("test");
        }
    }

    @Test
    public void reachingTheThresholdIsObservable() {
        SessionImpl session = session();
        try {
            int threshold = SessionImpl.MAX_CONSECUTIVE_DECOMPRESS_FAILURES;
            assertTrue("阈值必须是个可观测的正数（0 会让判据永假）", threshold > 0);
            int last = 0;
            for (int i = 1; i <= threshold; i++) {
                last = session.recordDecompressFailure();
                assertTrue("第 " + i + " 次失败还没到阈值", last < threshold || i == threshold);
            }
            assertEquals("第 " + threshold + " 次必须正好达到阈值（调用方据此关会话）",
                    threshold, last);
            assertEquals("再多一次也不会回到阈值以下", threshold + 1, session.recordDecompressFailure());
        } finally {
            session.close("test");
        }
    }

    @Test
    public void alternatingFailureAndSuccessNeverReachesThreshold() {
        SessionImpl session = session();
        try {
            // 好帧坏帧交替：每坏一次就被下一次成功清零，永远到不了阈值
            for (int i = 0; i < SessionImpl.MAX_CONSECUTIVE_DECOMPRESS_FAILURES * 3; i++) {
                assertEquals("交替场景下连续计数必须恒为 1", 1, session.recordDecompressFailure());
                session.resetDecompressFailures();
            }
        } finally {
            session.close("test");
        }
    }
}
