package com.zyd.game.gameserver.constant;

import org.junit.Test;

import java.util.Calendar;

import static org.junit.Assert.*;

/**
 * {@link TimeScope} 的口径（纯逻辑，不连库、不启引擎）。
 *
 * <h2>为什么值得单独测</h2>
 * 这个枚举是"服务器日"的唯一口径：每日刷新、周刷新、开服第 N 天都按它算。
 * 算错的表现不是异常，而是"数据落到上一/下一周期"——排行榜清零时间不对、签到多算一天、
 * 限时道具提前过期，全都不会报错。
 *
 * <h2>它守的是「统一成一个版本」这件事</h2>
 * 2026-11-12 之前，同一套口径存在两份（本类 + 外部的 {@code misc.util.TimeScope}），
 * 而平台里各有一处调用 —— 也就是说"服务器日"取决于调用点导入了哪一份。
 * 现在只保留本类；{@link #allScopesStillResolveByName()} 与
 * {@link #twoWeekScopeIsTheLongest()} 守住从外部实现并入的 5 个口径没有漏。
 *
 * <h2>为什么断言用相对量而不是绝对时间</h2>
 * {@code checkOutdate()} 依赖 {@code System.currentTimeMillis()}（周期会随真实时间推进），
 * 断言绝对时间只能在某个瞬间成立。所以这里断言的是恒等关系
 * （{@code getPreEndTimeMs() == getTimestamp() - getDuration()}）与"时:分:秒 等于枚举定义的"。
 */
public class TimeScopeTest {

    private static final long ONE_DAY_MS = 24L * 60 * 60 * 1000;
    private static final long ONE_WEEK_MS = 7 * ONE_DAY_MS;

    @Test
    public void serverDailyRefreshIsEveryDayAm8() {
        assertSame("服务器日 = 每天 8 点（改这里等于改全服的跨天口径）",
                TimeScope.EVERY_DAY_AM_8, TimeScope.SERVER_DAILY_REFRESH);
    }

    @Test
    public void refreshTimeOfDayIsTheSingleSourceForDailyBoundaries() {
        assertEquals("刷新时刻必须与枚举定义一致，按服务器日算天数的调用方都读它",
                java.time.LocalTime.of(8, 0), TimeScope.SERVER_DAILY_REFRESH.getRefreshTimeOfDay());
    }

    @Test
    public void durationsMatchTheDocumentedPeriod() {
        assertEquals(ONE_DAY_MS, TimeScope.EVERY_DAY_AM_0.getDuration());
        assertEquals(ONE_DAY_MS, TimeScope.EVERY_DAY_AM_6.getDuration());
        assertEquals(ONE_DAY_MS, TimeScope.EVERY_DAY_PM_10.getDuration());
        assertEquals(ONE_WEEK_MS, TimeScope.EVERY_WEEK_AM_3.getDuration());
        assertEquals(ONE_WEEK_MS, TimeScope.EVERY_WEEK_SATURDAY_AM_3.getDuration());
        assertEquals("两周口径的 duration 必须是 14 天，否则 getPreEndTimeMs 会落错周期",
                14 * ONE_DAY_MS, TimeScope.EVERY_TWO_WEEK_AM_4.getDuration());
    }

    @Test
    public void twoWeekScopeIsTheLongest() {
        long max = 0;
        for (TimeScope scope : TimeScope.values()) {
            max = Math.max(max, scope.getDuration());
        }
        assertEquals("并入的 EVERY_TWO_WEEK_AM_4 是最长周期", 14 * ONE_DAY_MS, max);
    }

    @Test
    public void allScopesStillResolveByName() {
        for (TimeScope scope : TimeScope.values()) {
            assertSame("按枚举名要能查回自己（配置串就是这样解析的）",
                    scope, TimeScope.getTimeScope(scope.name()));
        }
        assertNotNull("从外部实现并入的口径不能漏", TimeScope.getTimeScope("EVERY_TWO_WEEK_AM_4"));
        assertNotNull(TimeScope.getTimeScope("EVERY_WEEK_SATURDAY_AM_3"));
        assertNull("未知名字返回 null（调用方按默认口径处理）", TimeScope.getTimeScope("NOT_A_SCOPE"));
    }

    @Test
    public void preEndTimeIsStartOfThisPeriod() {
        for (TimeScope scope : TimeScope.values()) {
            assertEquals(scope.name() + "：上一周期的结束 == 本周期起点",
                    scope.getTimestamp() - scope.getDuration(), scope.getPreEndTimeMs());
        }
    }

    @Test
    public void beginCalendarAgreesWithBeginDateTime() {
        for (TimeScope scope : TimeScope.values()) {
            assertEquals(scope.name() + "：两个入口必须是同一个时间点",
                    scope.getBeginCalendar().getTimeInMillis(), scope.getBeginDateTime().getTime());
        }
    }

    @Test
    public void fix2BeginDateTimeMsAlignsTimeOfDayAndRollsBackBeforeTheBoundary() {
        TimeScope scope = TimeScope.EVERY_DAY_AM_8;

        // 刷新时刻之后：落在当天 08:00
        Calendar after = Calendar.getInstance();
        after.set(2026, Calendar.NOVEMBER, 12, 10, 30, 0);
        after.set(Calendar.MILLISECOND, 0);
        Calendar expectedSameDay = Calendar.getInstance();
        expectedSameDay.set(2026, Calendar.NOVEMBER, 12, 8, 0, 0);
        expectedSameDay.set(Calendar.MILLISECOND, 0);
        assertEquals("10:30 属于当天这一周期", expectedSameDay.getTimeInMillis(),
                scope.fix2BeginDateTimeMs(after.getTimeInMillis()));

        // 刷新时刻之前：落到前一天 08:00（本周期起点还没到）
        Calendar before = Calendar.getInstance();
        before.set(2026, Calendar.NOVEMBER, 12, 7, 30, 0);
        before.set(Calendar.MILLISECOND, 0);
        Calendar expectedPreviousDay = Calendar.getInstance();
        expectedPreviousDay.set(2026, Calendar.NOVEMBER, 11, 8, 0, 0);
        expectedPreviousDay.set(Calendar.MILLISECOND, 0);
        assertEquals("07:30 属于上一周期（不要\"修正\"成四舍五入，否则跨天统计多算一天）",
                expectedPreviousDay.getTimeInMillis(),
                scope.fix2BeginDateTimeMs(before.getTimeInMillis()));
    }

    @Test
    public void diffSecondsIsWithinOnePeriod() {
        for (TimeScope scope : TimeScope.values()) {
            int diff = scope.getDiffSeconds();
            assertTrue(scope.name() + "：至少 1 秒，实际 " + diff, diff >= 1);
            assertTrue(scope.name() + "：不超过一个周期，实际 " + diff + "，周期 " + (scope.getDuration() / 1000L),
                    diff <= scope.getDuration() / 1000L);
            assertTrue("minValue 只能抬高结果", scope.getDiffSeconds(60) >= 60);
        }
    }
}
