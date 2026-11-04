package com.zyd.game.misc.warzone.publish;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.time.ZoneOffset;

import org.junit.Test;

/**
 * 时间口径的验收：周期边界对齐本地零点、时区可切换、跨日边界、提前量与准备截止。
 *
 * <p>任务书 §8.5 明确要求「时间相关用例注入 Clock，不靠等到真实某一秒」——
 * 这里的做法更强一层：所有时间都是<b>显式参数</b>，连 Clock 都不需要，
 * 所以用例既不会慢也不会偶发失败。
 */
public class PublicationScheduleTest {

    private static final long HOUR = 3_600_000L;
    private static final long DAY = 86_400_000L;

    /** 2026-11-03 00:00 (UTC+8) 的毫秒值。 */
    private static final long NOV3_0000_CST = 1_793_635_200_000L;

    private static PublicationSchedule daily(ZoneOffset offset, long leadTime, long prepareBy) {
        return new PublicationSchedule("ranking", offset, 1, leadTime, prepareBy);
    }

    @Test
    public void periodShouldAlignToLocalMidnight() {
        PublicationSchedule schedule = daily(ZoneOffset.ofHours(8), DAY, HOUR);
        PublicationSchedule.PeriodWindow window = schedule.windowFor(NOV3_0000_CST + 5 * HOUR);
        assertEquals("2026-11-03", window.periodKey());
        assertEquals(NOV3_0000_CST, window.effectiveFromMs());
        assertEquals(NOV3_0000_CST + DAY, window.effectiveToMs());
    }

    @Test
    public void boundaryShouldBeLeftClosedRightOpen() {
        PublicationSchedule schedule = daily(ZoneOffset.ofHours(8), DAY, HOUR);
        assertEquals("2026-11-03", schedule.windowFor(NOV3_0000_CST).periodKey());
        assertEquals("2026-11-02", schedule.windowFor(NOV3_0000_CST - 1).periodKey());
        assertEquals("2026-11-04", schedule.windowFor(NOV3_0000_CST + DAY).periodKey());
    }

    @Test
    public void timezoneShouldChangeTheBoundary() {
        // NOV3 本身就是 UTC 的 2026-11-02T16:00Z：在 UTC 还是 11-02，在 UTC+8 已经是 11-03 00:00。
        assertEquals("2026-11-02", daily(ZoneOffset.UTC, DAY, HOUR).windowFor(NOV3_0000_CST).periodKey());
        assertEquals("2026-11-03", daily(ZoneOffset.ofHours(8), DAY, HOUR).windowFor(NOV3_0000_CST).periodKey());
    }

    @Test
    public void basisTimeShouldBePeriodStartNotRunTime() {
        PublicationSchedule schedule = daily(ZoneOffset.ofHours(8), DAY, HOUR);
        PublicationSchedule.PeriodWindow window = schedule.windowFor(NOV3_0000_CST + 20 * HOUR);
        assertEquals("计算基准取生效起点：提前一天准备时按运行时刻算会错误排除刚够天数的服",
                window.effectiveFromMs(), window.basisMs());
        assertTrue(window.basisMs() < NOV3_0000_CST + 20 * HOUR);
    }

    @Test
    public void weeklyPeriodShouldKeepTheSameStartDay() {
        PublicationSchedule schedule = new PublicationSchedule("ranking", ZoneOffset.ofHours(8), 7, DAY, HOUR);
        PublicationSchedule.PeriodWindow first = schedule.windowFor(NOV3_0000_CST + HOUR);
        // 周周期按「epoch 天整除 7」对齐，所以 11-03 所在的周从 10-29 起；11-04 仍在同一周内。
        PublicationSchedule.PeriodWindow sameWeek = schedule.windowFor(NOV3_0000_CST + DAY);
        assertEquals(first.periodKey(), sameWeek.periodKey());
        assertEquals(7 * DAY, first.effectiveToMs() - first.effectiveFromMs());
        PublicationSchedule.PeriodWindow nextWeek = schedule.windowFor(NOV3_0000_CST + 2 * DAY);
        assertEquals(first.effectiveToMs(), nextWeek.effectiveFromMs());
    }

    @Test
    public void nextPeriodShouldStartWhereCurrentEnds() {
        PublicationSchedule schedule = daily(ZoneOffset.ofHours(8), DAY, HOUR);
        PublicationSchedule.PeriodWindow current = schedule.windowFor(NOV3_0000_CST + HOUR);
        PublicationSchedule.PeriodWindow next = schedule.nextAfter(NOV3_0000_CST + HOUR);
        assertEquals(current.effectiveToMs(), next.effectiveFromMs());
        assertEquals("2026-11-04", next.periodKey());
    }

    @Test
    public void dueAndDeadlineShouldBeRelativeToEffectiveStart() {
        PublicationSchedule schedule = daily(ZoneOffset.ofHours(8), 6 * HOUR, 2 * HOUR);
        PublicationSchedule.PeriodWindow window = schedule.windowFor(NOV3_0000_CST + HOUR);
        assertEquals(NOV3_0000_CST - 6 * HOUR, schedule.dueAt(window));
        assertEquals(NOV3_0000_CST - 2 * HOUR, schedule.prepareDeadlineAt(window));
    }

    @Test
    public void prepareDeadlineLaterThanLeadTimeShouldBeRejected() {
        try {
            daily(ZoneOffset.ofHours(8), 2 * HOUR, 6 * HOUR);
            fail("准备截止晚于提前量等于「允许发布的时间窗为空」，必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要说清后果，实际：" + expected.getMessage(),
                    expected.getMessage().contains("允许发布的时间窗为空"));
        }
    }

    @Test
    public void invalidPeriodLengthShouldBeRejected() {
        try {
            new PublicationSchedule("ranking", ZoneOffset.UTC, 0, DAY, HOUR);
            fail("周期长度必须为正");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("periodDays 必须为正"));
        }
    }
}