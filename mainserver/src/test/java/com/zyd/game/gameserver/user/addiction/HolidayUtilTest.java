package com.zyd.game.gameserver.user.addiction;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.time.DayOfWeek;
import java.time.LocalDateTime;

import org.junit.Test;

/**
 * {@link HolidayUtil} 的可玩时段判定（纯逻辑）。
 *
 * <h2>为什么值得单独测</h2>
 * 这条判定直接决定"未成年人现在能不能玩"。算宽了是<b>违规</b>（监管口径），算窄了是客诉。
 * 而它不报错、不打日志，只在"能不能进游戏"上体现。
 *
 * <h2>四条口径</h2>
 * <ol>
 *   <li>只有<b>周五 / 周六 / 周日</b>（或法定节假日）可玩 —— <b>周五也算</b>，这是最容易记错的一条；</li>
 *   <li>时段 20:00–21:00，<b>左闭右开</b>：21:00 整已经不可玩；</li>
 *   <li>节假日表<b>只有 2024 年</b>（现状，见类注释）；</li>
 *   <li>周一至周四、且非节假日 → 任何时间都不可玩。</li>
 * </ol>
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code DayOfWeek.FRIDAY} 从可玩日里去掉 → {@link #fridayIsPlayable()} 红。
 */
public class HolidayUtilTest {

    @Test
    public void fridayIsPlayable() {
        LocalDateTime friday = LocalDateTime.of(2026, 11, 13, 20, 30); // 2026-11-13 是周五
        assertEquals(DayOfWeek.FRIDAY, friday.getDayOfWeek());
        assertTrue("周五算可玩日（最容易被记错的一条）", HolidayUtil.isUnAdultCanPlay(friday));
    }

    @Test
    public void weekendIsPlayableOnlyInsideTheHour() {
        LocalDateTime saturday = LocalDateTime.of(2026, 11, 14, 0, 0);
        assertEquals(DayOfWeek.SATURDAY, saturday.getDayOfWeek());
        assertFalse("19:59 还不行", HolidayUtil.isUnAdultCanPlay(saturday.withHour(19).withMinute(59)));
        assertTrue("20:30 可以", HolidayUtil.isUnAdultCanPlay(saturday.withHour(20).withMinute(30)));
        assertFalse("21:00 整已经不行（右开）", HolidayUtil.isUnAdultCanPlay(saturday.withHour(21).withMinute(0)));
        assertFalse("22:00 不行", HolidayUtil.isUnAdultCanPlay(saturday.withHour(22).withMinute(0)));
    }

    @Test
    public void weekdayIsNeverPlayable() {
        LocalDateTime monday = LocalDateTime.of(2026, 11, 9, 20, 30); // 2026-11-09 是周一
        assertEquals(DayOfWeek.MONDAY, monday.getDayOfWeek());
        assertFalse("周一 20:30 不可玩", HolidayUtil.isUnAdultCanPlay(monday));
        assertFalse("周二 20:30 不可玩", HolidayUtil.isUnAdultCanPlay(monday.plusDays(1)));
    }

    @Test
    public void holidayTableOnlyCovers2024() {
        assertEquals("节假日表是 2024 年的（7 段），2025 起没有数据", 7, HolidayUtil.holidayPeriodCount());
        assertTrue("2024 年国庆在表里", HolidayUtil.isDuringHolidayPeriod(
                LocalDateTime.of(2024, 10, 2, 12, 0)));
        assertFalse("2025 年国庆不在表里 —— 于是只按周五/六/日判定", HolidayUtil.isDuringHolidayPeriod(
                LocalDateTime.of(2025, 10, 2, 12, 0)));
    }

    @Test
    public void holidayMakesAWeekdayPlayable() {
        // 2024-10-02 是周三，但它是法定节假日 → 20:30 可玩
        LocalDateTime holidayWeekday = LocalDateTime.of(2024, 10, 2, 20, 30);
        assertEquals(DayOfWeek.WEDNESDAY, holidayWeekday.getDayOfWeek());
        assertTrue("节假日让工作日也可玩", HolidayUtil.isUnAdultCanPlay(holidayWeekday));
    }
}
