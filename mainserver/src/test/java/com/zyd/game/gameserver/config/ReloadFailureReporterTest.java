package com.zyd.game.gameserver.config;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link ReloadFailureReporter} 的三条契约：<b>只推增量</b>、<b>负增量不推</b>、<b>键路径固定</b>。
 *
 * <h2>为什么这三条值得测</h2>
 * 推错了不会报错：推绝对值会让读数随每轮上报翻倍（看起来像「一直在失败」），
 * 推负增量会让读数倒退（看起来像「采集端坏了」），键路径写错则读数出现在没人看的序列里。
 * 三种都只在<b>事后查读数</b>时才被发现，而那正是这个出口存在的唯一理由。
 *
 * <h2>敏感性（1:1，2026-12-12 实测）</h2>
 * <ul>
 *   <li>{@code report} 里推绝对值而不是差额 → {@link #secondReportPushesOnlyTheDelta()} 红（{@code 1} 变 {@code 3}）；</li>
 *   <li>去掉 {@code > last} 的判断（负增量也推） → {@link #counterResetIsReportedButNotPushed()} 红（调用数 2 变 3）；</li>
 *   <li>把 {@code packageState} 的序列名改成 {@code common} → 三条带序列名的断言一起红
 *       （{@link #firstReportPushesBothCachesWithTheirOwnSeries()} /
 *       {@link #secondReportPushesOnlyTheDelta()} / {@link #onlyTheCacheThatGrewIsPushed()}），
 *       即「合并成一个序列」这种错法不会被静默放过。</li>
 * </ul>
 */
public class ReloadFailureReporterTest {

    /** 记录每次推送：增量 + 键路径（拼成 {@code a|b|c} 便于断言）。 */
    private static final class RecordingSink implements ReloadFailureReporter.CounterSink {

        private final List<String> calls = new ArrayList<String>();

        @Override
        public void increaseCounter(long increment, Object... keys) {
            StringBuilder name = new StringBuilder();
            for (int i = 0; i < keys.length; i++) {
                if (i > 0) {
                    name.append('|');
                }
                name.append(keys[i]);
            }
            calls.add(increment + " " + name);
        }
    }

    @Test
    public void firstReportPushesBothCachesWithTheirOwnSeries() {
        RecordingSink sink = new RecordingSink();
        ReloadFailureReporter reporter = new ReloadFailureReporter(sink);

        assertEquals("首次上报的变化量就是当时的累计数", 3L, reporter.report(2L, 1L));

        assertEquals("两个缓存必须各一条序列（合并成一个就答不了「哪一张表在失败」）：" + sink.calls,
                "[2 ConfigReload|common|failures, 1 ConfigReload|packageState|failures]", sink.calls.toString());
    }

    @Test
    public void secondReportPushesOnlyTheDelta() {
        RecordingSink sink = new RecordingSink();
        ReloadFailureReporter reporter = new ReloadFailureReporter(sink);

        reporter.report(2L, 1L);
        assertEquals("没变化时既不该推也不该报警", 0L, reporter.report(2L, 1L));

        assertEquals("第二次只推差额 1（推绝对值会变成 3，读数翻倍）", 1L, reporter.report(3L, 1L));
        assertEquals("[2 ConfigReload|common|failures, 1 ConfigReload|packageState|failures,"
                        + " 1 ConfigReload|common|failures]",
                sink.calls.toString());
    }

    @Test
    public void onlyTheCacheThatGrewIsPushed() {
        RecordingSink sink = new RecordingSink();
        ReloadFailureReporter reporter = new ReloadFailureReporter(sink);

        reporter.report(0L, 0L);
        assertEquals("什么都没失败过时不该产生任何序列", 0, sink.calls.size());

        reporter.report(0L, 4L);
        assertEquals("[4 ConfigReload|packageState|failures]", sink.calls.toString());
        assertTrue("只有失败的那一张表出现序列", sink.calls.get(0).contains(ReloadFailureReporter.CACHE_PACKAGE_STATE));
    }

    /**
     * 计数下降（重建缓存）时<b>只回报变化量、不改出口</b>。
     *
     * <p>出口只能累加，推负增量会让读数倒退；而「读数倒退」在采集端看起来像采错了，
     * 比「偏大」更难解释。调用方拿到负值后自己打一条 INFO 线索。
     */
    @Test
    public void counterResetIsReportedButNotPushed() {
        RecordingSink sink = new RecordingSink();
        ReloadFailureReporter reporter = new ReloadFailureReporter(sink);

        reporter.report(5L, 2L);
        int beforeReset = sink.calls.size();

        assertEquals("下降要如实回报（调用方据此打「被重置」的日志）", -7L, reporter.report(0L, 0L));
        assertEquals("负增量不能推到出口（出口只能累加）", beforeReset, sink.calls.size());
    }

    /** 键路径不含 {@code |}：出口用它拼序列名，键里带分隔符会与别的序列撞名。 */
    @Test
    public void keysNeverContainTheSeparator() {
        assertTrue(ReloadFailureReporter.KEY_CATEGORY.indexOf('|') < 0);
        assertTrue(ReloadFailureReporter.KEY_METRIC_FAILURES.indexOf('|') < 0);
        assertTrue(ReloadFailureReporter.CACHE_COMMON.indexOf('|') < 0);
        assertTrue(ReloadFailureReporter.CACHE_PACKAGE_STATE.indexOf('|') < 0);
    }
}