package com.zyd.game.gameserver.zone.config;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Date;

import com.zyd.game.gameserver.constant.TimeScope;

/**
 * <b>开服天数口径（纯函数）</b>：以「当天 08:00」为跨天基准，开服当天算第 1 天；未到开服时间返回 0。
 *
 * <p><b>为什么抽成独立类</b>：同一个口径有两类调用方 —— 活着的区服（{@link ZoneConfig#getOpenDays(long)}）
 * 与<b>已被合掉的老区</b>（运行期只保留了它的开服时间，没有完整配置）。两处各写一遍必然漂移，
 * 而漂移的表现是「合服后同一个玩家看到的活动天数变了」，不报错。
 *
 * <p><b>刷新时间基准</b>来自 {@link TimeScope#SERVER_DAILY_REFRESH}（当前是每天 08:00），
 * 本类<b>不硬编码</b> —— 改刷新时间只改那一处。用本机时区把时间点换算成「服务器日」再相减。
 *
 * <p><b>null 开服时间返回 0</b>：调用方（合服后的老区查询）可能拿不到开服时间；
 * 返回 0 比抛 NPE 更符合「不知道就当作没开服」的语义。
 *
 * <p><b>并发</b>：无状态，可被任意线程调用。
 */
public final class ZoneOpenDays {

    /** 服务器日刷新时刻（时:分:秒），唯一来源是 {@link TimeScope#SERVER_DAILY_REFRESH}。 */
    private static final LocalTime REFRESH_TIME = TimeScope.SERVER_DAILY_REFRESH.getRefreshTimeOfDay();

    private ZoneOpenDays() {
    }

    /**
     * @param openDateTime 开服时间；{@code null} 返回 0
     * @param nowMs        当前时间（epoch 毫秒）
     * @return 开服天数（开服当天为 1）；未到开服时间返回 0
     */
    public static int between(Date openDateTime, long nowMs) {
        if (openDateTime == null) {
            return 0;
        }
        return between(openDateTime.getTime(), nowMs);
    }

    /**
     * @param openMs 开服时间（epoch 毫秒）
     * @param nowMs  当前时间（epoch 毫秒）
     * @return 开服天数（开服当天为 1）；未到开服时间返回 0
     */
    public static int between(long openMs, long nowMs) {
        LocalDate openDate = serverDay(openMs);
        LocalDate nowDate = serverDay(nowMs);
        return (int) Math.max(0L, nowDate.toEpochDay() - openDate.toEpochDay() + 1);
    }

    /** 把 epoch 毫秒换算成「服务器日」：08:00 之前算前一天。 */
    private static LocalDate serverDay(long epochMs) {
        LocalDateTime dateTime = Instant.ofEpochMilli(epochMs)
                .atZone(ZoneId.systemDefault())
                .toLocalDateTime();
        return dateTime.toLocalTime().isBefore(REFRESH_TIME)
                ? dateTime.toLocalDate().minusDays(1)
                : dateTime.toLocalDate();
    }
}
