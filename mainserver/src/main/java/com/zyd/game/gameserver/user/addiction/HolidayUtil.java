package com.zyd.game.gameserver.user.addiction;

import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.Month;
import java.util.ArrayList;
import java.util.List;

/**
 * <b>防沉迷的"可玩时段"判定</b>：未成年人只在<b>周五 / 周六 / 周日或法定节假日的 20:00–21:00</b> 可玩。
 *
 * <p><b>口径来源</b>：新闻出版署 2021 年通知（每周五、六、日及法定节假日 20:00–21:00，每日 1 小时）。
 * 周五也算 —— 这是最容易记错的一条（很多人记成"周六日"）。
 *
 * <p><b>节假日表只到 2024 年，这是「现状」不是遗漏</b>：{@link #HOLIDAY_PERIODS} 里是 2024 年的
 * 法定节假日区间（与外部实现逐条一致）。<b>2025 年及以后没有数据</b>，于是当前实际生效的判定只有
 * "周五/六/日 20:00–21:00"这一条。要不要补、由谁维护，是<b>运营口径</b> ——
 * 这里不擅自推算未来节假日（算错等于给未成年人多开或多关时段，且没有任何报错）。
 * 补数据时只改 {@link #HOLIDAY_PERIODS}，不要动判定逻辑。
 *
 * <p><b>时间用 {@link LocalDateTime#now()}（本机时区）</b>：与外部实现一致。防沉迷是"面向玩家的钟点"，
 * 玩家看到的 20:00 是他所在时区的 20:00；服务器统一时区部署时两者相同。这条在跨时区部署下是
 * 已知偏差，属于产品口径而不是实现缺陷。
 *
 * <p><b>并发</b>：无状态（只有不可变的静态表），可被任意线程调用。
 */
public final class HolidayUtil {

    /** 法定节假日区间（<b>只有 2024 年</b>，见类注释）。 */
    private static final List<HolidayPeriod> HOLIDAY_PERIODS = new ArrayList<HolidayPeriod>();

    /** 可玩时段：每天 20:00 起、21:00 止（左闭右开 —— 21:00 整已经不可玩）。 */
    private static final LocalTime PLAY_START = LocalTime.of(20, 0);

    private static final LocalTime PLAY_END = LocalTime.of(21, 0);

    static {
        HOLIDAY_PERIODS.add(new HolidayPeriod(LocalDateTime.of(2024, Month.JANUARY, 1, 0, 0),
                LocalDateTime.of(2024, Month.JANUARY, 1, 23, 59)));
        HOLIDAY_PERIODS.add(new HolidayPeriod(LocalDateTime.of(2024, Month.FEBRUARY, 5, 0, 0),
                LocalDateTime.of(2024, Month.FEBRUARY, 8, 23, 59)));
        HOLIDAY_PERIODS.add(new HolidayPeriod(LocalDateTime.of(2024, Month.APRIL, 5, 0, 0),
                LocalDateTime.of(2024, Month.APRIL, 5, 23, 59)));
        HOLIDAY_PERIODS.add(new HolidayPeriod(LocalDateTime.of(2024, Month.APRIL, 29, 0, 0),
                LocalDateTime.of(2024, Month.MAY, 1, 23, 59)));
        HOLIDAY_PERIODS.add(new HolidayPeriod(LocalDateTime.of(2024, Month.JUNE, 7, 0, 0),
                LocalDateTime.of(2024, Month.JUNE, 7, 23, 59)));
        HOLIDAY_PERIODS.add(new HolidayPeriod(LocalDateTime.of(2024, Month.SEPTEMBER, 13, 0, 0),
                LocalDateTime.of(2024, Month.SEPTEMBER, 13, 23, 59)));
        HOLIDAY_PERIODS.add(new HolidayPeriod(LocalDateTime.of(2024, Month.OCTOBER, 1, 0, 0),
                LocalDateTime.of(2024, Month.OCTOBER, 3, 23, 59)));
    }

    private HolidayUtil() {
    }

    /** 现在是否处于"未成年人可玩"时段。 */
    public static boolean isUnAdultCanPlayNow() {
        return isUnAdultCanPlay(LocalDateTime.now());
    }

    /**
     * 给定时刻是否处于可玩时段（用例用这个重载，避免依赖真实时钟）。
     *
     * @param dateTime 待判定的时刻（本机时区）
     */
    public static boolean isUnAdultCanPlay(LocalDateTime dateTime) {
        DayOfWeek dayOfWeek = dateTime.getDayOfWeek();
        boolean playableDay = dayOfWeek == DayOfWeek.FRIDAY
                || dayOfWeek == DayOfWeek.SATURDAY
                || dayOfWeek == DayOfWeek.SUNDAY
                || isDuringHolidayPeriod(dateTime);
        if (!playableDay) {
            return false;
        }
        LocalTime time = dateTime.toLocalTime();
        return time.isAfter(PLAY_START) && time.isBefore(PLAY_END);
    }

    /** 是否落在法定节假日区间内（区间两端都是开区间，与外部实现一致）。 */
    static boolean isDuringHolidayPeriod(LocalDateTime dateTime) {
        for (HolidayPeriod period : HOLIDAY_PERIODS) {
            if (dateTime.isAfter(period.startTime) && dateTime.isBefore(period.endTime)) {
                return true;
            }
        }
        return false;
    }

    /** 节假日表里的区间数（用例断言"表非空且只有 2024 年"）。 */
    static int holidayPeriodCount() {
        return HOLIDAY_PERIODS.size();
    }

    /** 一段法定节假日。 */
    private static final class HolidayPeriod {

        private final LocalDateTime startTime;

        private final LocalDateTime endTime;

        HolidayPeriod(LocalDateTime startTime, LocalDateTime endTime) {
            this.startTime = startTime;
            this.endTime = endTime;
        }
    }
}