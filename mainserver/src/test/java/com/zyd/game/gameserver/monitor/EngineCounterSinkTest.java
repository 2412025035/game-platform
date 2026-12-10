package com.zyd.game.gameserver.monitor;

import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.*;

/**
 * {@link EngineCounterSink} 的两条契约：<b>永不抛</b>、<b>按键路径聚合且可读</b>。
 *
 * <h2>为什么这两条值得单独测</h2>
 * 调用点全在调度器这些**每时每刻都在跑**的路径上（每个 job 四次计数）——
 * 一次漏判就是「上报出问题 → 调度停摆」，而那种现象看起来像「任务卡住了」，
 * 排查方向会被引到业务逻辑上。另一面，聚合错了不会报错：读数少一个数量级、
 * 或者所有作业混成一个序列，面板看起来仍然「有数字」。
 *
 * <h2>敏感性（1:1，2026-11-23 实测）</h2>
 * <ul>
 *   <li>{@code increaseCounter} 里不判 {@code keys} 为 null → {@link #nullOrBlankKeysAreDroppedNotThrown()} 红；</li>
 *   <li>去掉上限检查 → {@link #capDropsNewSeriesButKeepsExistingOnes()} 红（序列数变成 3）；</li>
 *   <li>把键路径改成只取第一个键 → {@link #aggregatesByKeyPath()} 红（不同作业混成一个序列）。</li>
 * </ul>
 *
 * <p>每个用例各建一个实例，互不影响；{@link EngineCounterSink#INSTANCE} 只用于「不抛」的两条。
 */
public class EngineCounterSinkTest {

    @Test
    public void neverThrows() {
        try {
            EngineCounterSink.INSTANCE.increaseCounter(1L, "test.counter");
        } catch (Throwable t) {
            fail("指标上报不得影响业务：这条调用点在调度器热路径上，抛出去等于调度停摆。实际抛了 " + t);
        }
    }

    @Test
    public void repeatedCallsStaySilentAndSafe() {
        try {
            // 提示只打一次（AtomicBoolean 闸门），但「不抛」是每次都要成立的
            EngineCounterSink.INSTANCE.increaseCounter(1L, "test.counter");
            EngineCounterSink.INSTANCE.increaseCounter(5L, "test.counter", "tag");
        } catch (Throwable t) {
            fail("连续调用同样不得抛：" + t);
        }
    }

    @Test
    public void nullKeysDoNotEscape() {
        try {
            EngineCounterSink.INSTANCE.increaseCounter(1L, (Object[]) null);
            EngineCounterSink.INSTANCE.increaseCounter(1L, "k", null);
        } catch (Throwable t) {
            fail("调用方传了 null 键也不能把异常抛回去 —— 上报是观测，不该有前置校验的责任： " + t);
        }
    }

    /** 同一键路径累加到同一个序列；不同作业类型必须是不同序列（否则「谁在堆积」答不了）。 */
    @Test
    public void aggregatesByKeyPath() {
        EngineCounterSink sink = new EngineCounterSink(16);

        sink.increaseCounter(2L, "SchedulerStatus", "main", "DailyJob", "SubmitTaskNum");
        sink.increaseCounter(3L, "SchedulerStatus", "main", "DailyJob", "SubmitTaskNum");
        sink.increaseCounter(1L, "SchedulerStatus", "main", "HeartbeatJob", "SubmitTaskNum");

        Map<String, Long> snapshot = sink.snapshot();
        assertEquals(5L, snapshot.get("SchedulerStatus|main|DailyJob|SubmitTaskNum").longValue());
        assertEquals(1L, snapshot.get("SchedulerStatus|main|HeartbeatJob|SubmitTaskNum").longValue());
        assertEquals("两个作业类型必须是两个序列", 2, sink.seriesCount());
    }

    /** 快照按序列名升序：GM 输出与用例断言都需要稳定顺序。 */
    @Test
    public void snapshotIsSortedBySeriesName() {
        EngineCounterSink sink = new EngineCounterSink(8);
        sink.increaseCounter(1L, "b");
        sink.increaseCounter(1L, "a");
        sink.increaseCounter(1L, "c");

        assertEquals("[a, b, c]", sink.snapshot().keySet().toString());
    }

    /** 非字符串键按 {@code String.valueOf} 参与序列名（指标名可能是枚举或数字）。 */
    @Test
    public void nonStringKeysAreStringified() {
        EngineCounterSink sink = new EngineCounterSink(8);
        sink.increaseCounter(7L, "k", 42);

        assertEquals(7L, sink.snapshot().get("k|42").longValue());
    }

    /**
     * 超上限只丢新序列，已有序列继续累加，且丢弃数可见。
     *
     * <p>为什么不能「超限就清空重来」：清空会把已经攒了很久的读数一起丢掉，
     * 而运维看到的是「归零」——那比丢弃更难解释。
     */
    @Test
    public void capDropsNewSeriesButKeepsExistingOnes() {
        EngineCounterSink sink = new EngineCounterSink(2);
        sink.increaseCounter(1L, "a");
        sink.increaseCounter(1L, "b");
        sink.increaseCounter(1L, "c");
        sink.increaseCounter(1L, "a");

        assertEquals(2, sink.seriesCount());
        assertEquals(2L, sink.snapshot().get("a").longValue());
        assertEquals(1L, sink.droppedCount());
    }

    /** 空键路径一律丢弃（渲染成「(unnamed)」会把不同来源混成一个序列）。 */
    @Test
    public void nullOrBlankKeysAreDroppedNotThrown() {
        EngineCounterSink sink = new EngineCounterSink(4);

        sink.increaseCounter(1L, (Object[]) null);
        sink.increaseCounter(1L, "k", null);
        sink.increaseCounter(1L, "");
        sink.increaseCounter(1L);

        assertEquals(0, sink.seriesCount());
        assertEquals(4L, sink.droppedCount());
        assertNull(EngineCounterSink.seriesName(null));
        assertTrue("空键必须返回 null（由调用方丢弃），不能拼出空串序列",
                EngineCounterSink.seriesName(new Object[] { "" }) == null);
    }
}
