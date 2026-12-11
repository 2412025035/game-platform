package com.zyd.game.engine.demo.metrics;

import com.zyd.game.engine.demo.metrics.RateLoggingMetrics.Delta;
import com.zyd.game.engine.demo.metrics.RateLoggingMetrics.Snapshot;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link RateLoggingMetrics} 的用例：<b>全部是纯函数式的，不 sleep、不读时钟、不启线程</b>。
 * <p>
 * 为什么要这样写：速率与压缩比是「除法 + 窗口差分」，它们出错的方式（分母取错、把累计当增量、
 * 把 n/a 写成 0）都能由给定输入直接暴露。若用真实时钟加 sleep 来测，用例会既慢又抖，
 * 而且没人能算清「断言 3 B/s 应该等于多少」。所以这里把 {@code System.nanoTime()} 换成
 * 常量推进，断言的是算式本身。
 * <p>
 * {@link RateLoggingMetrics#start()} 与定时线程<b>不在</b>本用例范围内：它只做打印，
 * 断言它等于断言 SLF4J 的输出格式，那种用例改一次日志措辞就会红，没有价值。
 */
public class RateLoggingMetricsTest {

    /** 一秒的纳秒数（本用例统一用整秒推进，方便心算）。 */
    private static final long ONE_SECOND_NANOS = 1_000_000_000L;

    /** 构造一个只有出站字节的快照。 */
    private static Snapshot outbound(long bytes) {
        return new Snapshot(bytes, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    /** 构造一个只有压缩相关字段的快照。 */
    private static Snapshot compressed(long ok, long fail, long wireBytes, long plainBytes) {
        return new Snapshot(0, 0, 0, ok, fail, wireBytes, plainBytes, 0, 0, 0, 0);
    }

    /**
     * 每个回调都要落到对应的计数器上，且 {@code ok=false} 的帧<b>不</b>累加字节。
     * <p>
     * 这条用例守的是「接口回调名 → 字段」的映射：映射错了，后面所有速率与压缩比都会
     * 算在一个错误的量上，而日志看起来完全正常。
     */
    @Test
    public void callbacksAccumulateIntoSnapshot() {
        RateLoggingMetrics metrics = new RateLoggingMetrics();
        metrics.onOutboundBytes(100);
        metrics.onOutboundBytes(50);
        metrics.onInboundFrame((byte) 2, 100);
        metrics.onOutboundFrame((byte) 4, 1);
        metrics.onCompressedFrame(true, 40, 400);
        metrics.onCompressedFrame(false, 30, 0);
        metrics.onCleartextCmdPbRequest((byte) 2);
        metrics.onRequestRejected();
        metrics.onSessionOpened();
        metrics.onSessionClosed();

        Snapshot snapshot = metrics.snapshot();
        assertEquals(150, snapshot.outboundBytes());
        assertEquals(1, snapshot.outboundFrames());
        assertEquals(1, snapshot.inboundFrames());
        assertEquals(1, snapshot.compressedOk());
        assertEquals(1, snapshot.compressedFail());
        assertEquals(40, snapshot.compressedWireBytes());
        assertEquals(400, snapshot.compressedPlainBytes());
        assertEquals(1, snapshot.cleartextCmdPb());
        assertEquals(1, snapshot.requestRejected());
        assertEquals(1, snapshot.sessionsOpened());
        assertEquals(1, snapshot.sessionsClosed());
    }

    /**
     * 速率必须由<b>两次快照的差</b>算出来，不是拿累计数除以窗口。
     * <p>
     * 这是速率类实现最常见的一个错：第二秒把「累计 7000 B」当成「本秒 7000 B/s」。
     * 用例让第二秒只新增 4000 B，断言得到 4000 而不是 7000 —— 一旦有人把累计当增量，
     * 这条立刻红。
     */
    @Test
    public void rateIsDeltaNotCumulativeTotal() {
        Delta firstSecond = RateLoggingMetrics.between(Snapshot.ZERO, outbound(3000), ONE_SECOND_NANOS);
        assertEquals(3000, firstSecond.outboundBytes());
        assertEquals(3000.0, firstSecond.outboundBytesPerSecond(), 1e-9);

        Delta secondSecond = RateLoggingMetrics.between(outbound(3000), outbound(7000), ONE_SECOND_NANOS);
        assertEquals(4000, secondSecond.outboundBytes());
        assertEquals(4000.0, secondSecond.outboundBytesPerSecond(), 1e-9);
    }

    /**
     * 压缩比 = 窗口内明文 / 窗口内压缩后字节，且只统计窗口内的增量。
     * <p>
     * 第二个窗口故意让累计值变大而窗口值变小（累计 4000→5000 明文、1000→1500 线上），
     * 断言压缩比是 2.0 而不是累计的 3.33 —— 混淆口径时这条会红。
     */
    @Test
    public void compressionRatioUsesWindowIncrement() {
        Delta firstSecond = RateLoggingMetrics.between(
                Snapshot.ZERO, compressed(2, 0, 1000, 4000), ONE_SECOND_NANOS);
        assertEquals(4.0, firstSecond.compressionRatio(), 1e-9);
        assertEquals(3000, firstSecond.savedBytes());

        Delta secondSecond = RateLoggingMetrics.between(
                compressed(2, 0, 1000, 4000), compressed(3, 0, 1500, 5000), ONE_SECOND_NANOS);
        assertEquals(500, secondSecond.compressedWireBytes());
        assertEquals(1000, secondSecond.compressedPlainBytes());
        assertEquals(2.0, secondSecond.compressionRatio(), 1e-9);
        assertEquals(500, secondSecond.savedBytes());
    }

    /**
     * 窗口内<b>没有</b>压缩帧时压缩比写成 {@code n/a}，而不是 {@code 0.00x}。
     * <p>
     * 「窗口内没有压缩帧」与「压缩没有效果」是两件事。这条用例把两者钉开：前者
     * {@code hasCompression()} 为假、{@code describe} 出 {@code n/a}；后者比值恰为 1.0。
     */
    @Test
    public void noCompressedFrameInWindowIsNotApplicable() {
        Delta idle = RateLoggingMetrics.between(Snapshot.ZERO, outbound(1024), ONE_SECOND_NANOS);
        assertFalse(idle.hasCompression());
        assertEquals(0.0, idle.compressionRatio(), 1e-9);
        String[] lines = RateLoggingMetrics.describe(idle);
        assertEquals(3, lines.length);
        assertTrue("窗口内没有压缩帧必须写 n/a，不能写 0.00x：" + lines[1],
                lines[1].contains("n/a"));

        Delta noGain = RateLoggingMetrics.between(
                Snapshot.ZERO, compressed(1, 0, 512, 512), ONE_SECOND_NANOS);
        assertTrue(noGain.hasCompression());
        assertEquals(1.0, noGain.compressionRatio(), 1e-9);
        assertTrue("压缩没效果必须是 1.00x 而不是 n/a：" + RateLoggingMetrics.describe(noGain)[1],
                RateLoggingMetrics.describe(noGain)[1].contains("1.00x"));
    }

    /**
     * {@code ok=false} 的帧只计入失败数，不污染压缩比。
     * <p>
     * 接口 javadoc 保证被拒时 {@code plainBytes} 为 0；假如实现把这种帧也算进分母，
     * 压缩比会被拉小（分母白加 30 B、分子加 0）。用例让 1 成功 + 2 失败，断言比值仍是
     * 400/100 = 4.0，失败速率是 2/s。
     */
    @Test
    public void rejectedFramesDoNotPolluteTheRatio() {
        Delta delta = RateLoggingMetrics.between(
                Snapshot.ZERO, compressed(1, 2, 100, 400), ONE_SECOND_NANOS);
        assertEquals(1, delta.compressedOk());
        assertEquals(2, delta.compressedFail());
        assertEquals(100, delta.compressedWireBytes());
        assertEquals(400, delta.compressedPlainBytes());
        assertEquals(4.0, delta.compressionRatio(), 1e-9);
        assertEquals(1.0, delta.compressedOkPerSecond(), 1e-9);
        assertEquals(2.0, delta.compressedFailPerSecond(), 1e-9);
    }

    /**
     * {@code prev} / {@code cur} 传反时必须抛异常，而不是算出一个负数速率。
     * <p>
     * 负速率在日志里会被当成「机器空闲」读过去；报错才有人修。
     */
    @Test
    public void reversedSnapshotsAreRejected() {
        try {
            RateLoggingMetrics.between(outbound(7000), outbound(3000), ONE_SECOND_NANOS);
            fail("prev 比 cur 大时必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue("报错要点名是哪个计数器：" + expected.getMessage(),
                    expected.getMessage().contains("outboundBytes"));
        }
    }

    /**
     * 窗口时长必须为正：{@code 0} 会除零（得到 Infinity 或 NaN），负数更是无意义。
     */
    @Test
    public void nonPositiveElapsedIsRejected() {
        for (long elapsed : new long[] {0L, -1L}) {
            try {
                RateLoggingMetrics.between(Snapshot.ZERO, outbound(1), elapsed);
                fail("elapsedNanos=" + elapsed + " 时必须抛 IllegalArgumentException");
            } catch (IllegalArgumentException expected) {
                assertTrue("报错要点名参数：" + expected.getMessage(),
                        expected.getMessage().contains("elapsedNanos"));
            }
        }
    }

    /**
     * 三行日志各自带自己的关键读数，且数字格式不随部署机 locale 变化。
     * <p>
     * 只断言「关键字在不在」与「小数点用点不用逗号」，不断言整行措辞 ——
     * 后者改一次文案就会红，属于无价值断言。
     */
    @Test
    public void describePrintsThreeLinesWithStableNumberFormat() {
        Delta delta = RateLoggingMetrics.between(Snapshot.ZERO,
                new Snapshot(4096, 8, 16, 4, 0, 2048, 8192, 2, 0, 3, 1),
                ONE_SECOND_NANOS);
        String[] lines = RateLoggingMetrics.describe(delta);
        assertEquals(3, lines.length);
        assertTrue(lines[0].contains("B/s"));
        assertTrue(lines[0].contains("4096"));
        assertTrue(lines[1].contains("4.00x"));
        assertFalse("数字里不能出现逗号小数点（locale 泄漏）：" + lines[1],
                lines[1].contains("4,00x"));
        assertTrue(lines[2].contains("明文 CmdPb"));
        assertTrue(lines[2].contains("背压拒绝"));
    }
}