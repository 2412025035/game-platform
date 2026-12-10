package com.zyd.game.gameserver.zone.config;

import static org.junit.Assert.assertEquals;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;

import org.junit.Test;

/**
 * {@link ZoneOpenDays} 的纯逻辑：08:00 跨天基准、开服当天算第 1 天、未开服返回 0。
 *
 * <h2>为什么值得单独测</h2>
 * 这个口径同时服务「活着的区服」与「已被合掉的老区」。算错的表现是「合服后玩家的活动天数变了」
 * 或「活动提前/延后一天」，都不会抛异常。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link ZoneOpenDays} 里的 {@code isBefore(REFRESH_TIME)} 去掉 →
 * {@link #beforeEightAmStillCountsAsPreviousServerDay()} 与 {@link #openBeforeEightAmBelongsToPreviousDay()} 红。
 */
public class ZoneOpenDaysTest {

    /** 用本机时区构造时间点，避免用例依赖固定时区而在别的机器上漂。 */
    private static long ms(int year, int month, int day, int hour, int minute) {
        return LocalDateTime.of(year, month, day, hour, minute)
                .atZone(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli();
    }

    @Test
    public void openDayCountsAsDayOne() {
        assertEquals(1, ZoneOpenDays.between(ms(2026, 1, 1, 10, 0), ms(2026, 1, 1, 23, 59)));
    }

    @Test
    public void beforeEightAmStillCountsAsPreviousServerDay() {
        // 2026-01-02 07:59 仍属于 2026-01-01 这个服务器日
        assertEquals(1, ZoneOpenDays.between(ms(2026, 1, 1, 10, 0), ms(2026, 1, 2, 7, 59)));
    }

    @Test
    public void atEightAmItIsTheNextServerDay() {
        assertEquals(2, ZoneOpenDays.between(ms(2026, 1, 1, 10, 0), ms(2026, 1, 2, 8, 0)));
    }

    @Test
    public void openBeforeEightAmBelongsToPreviousDay() {
        // 开服 2026-01-01 07:00 → 服务器日 2025-12-31；当前 2026-01-01 09:00 → 2026-01-01
        assertEquals(2, ZoneOpenDays.between(ms(2026, 1, 1, 7, 0), ms(2026, 1, 1, 9, 0)));
    }

    @Test
    public void futureOpenTimeIsZero() {
        assertEquals(0, ZoneOpenDays.between(ms(2026, 1, 2, 0, 0), ms(2026, 1, 1, 0, 0)));
    }

    @Test
    public void nullOpenTimeIsZero() {
        assertEquals(0, ZoneOpenDays.between((Date) null, ms(2026, 1, 1, 0, 0)));
    }

    @Test
    public void dateOverloadMatchesLongOverload() {
        long open = ms(2026, 1, 1, 10, 0);
        long now = ms(2026, 1, 2, 8, 0);
        assertEquals(ZoneOpenDays.between(open, now), ZoneOpenDays.between(new Date(open), now));
    }
}
