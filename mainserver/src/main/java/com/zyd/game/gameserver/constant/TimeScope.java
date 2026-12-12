package com.zyd.game.gameserver.constant;

import com.zyd.game.base.util.Dates;
import com.zyd.game.base.util.Preconditions;
import com.zyd.game.gameserver.log.MainLogger;

import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>「一天/一周里的哪个时刻」的口径表</b>：给周期刷新、每日重置、活动起止提供一个可枚举的时间基。
 *
 * <p><b>枚举名是线上契约</b>：{@link #getTimeScope(String)} 按枚举名查找，而枚举名会被配置串引用，
 * 改名等于让线上配置解析成 {@code null}。新增口径只能追加，不能重命名已有项。
 *
 * <p><b>为什么每项还带一个起始时间</b>：周期不是「从 0 点起算」，而是以某项的基准时刻为锚
 * 往后推整周期（{@code duration}）。基准写死成历史值是为了让滚动到某一天时结果不变 ——
 * 换成 {@code LocalDate.now()} 起算，跨机器跨时区会算出不同的窗口边界。
 *
 * <p><b>并发</b>：枚举常量不可变；{@link #getTimeScope(String)} 读的是静态初始化好的表，
 * 可跨线程调用。
 */
public enum TimeScope {

    /*
     * 枚举名是线上契约（{@link #getTimeScope(String)} 按名查找，配置串会引用它），
     * 所以既有名字只允许追加、不允许删除或改名。
     *
     * 2026-12-12 修复：工作树曾把常量砍到只剩 EVERY_DAY_AM_0 / EVERY_DAY_AM_4，
     * 使 TimeScopeTest（引用 8 点 / 6 点 / 22 点与周、双周口径）编译不过；
     * 这里按 HEAD 原样补回全部既有口径。
     */
    /** 每天凌晨0点更新 */
    EVERY_DAY_AM_0("2015-10-14 00:00:00", 24 * 60 * 60 * 1000L),
    // 每天凌晨1点更新
    EVERY_DAY_AM_1("2015-06-01 01:00:00", 24 * 60 * 60 * 1000L),
    // 每天凌晨4点更新
    EVERY_DAY_AM_4("2015-06-01 04:00:00", 24 * 60 * 60 * 1000L),
    // 每天凌晨5点更新
    EVERY_DAY_AM_5("2015-06-01 05:00:00", 24 * 60 * 60 * 1000L),
    // 每天凌晨8点更新
    EVERY_DAY_AM_8("2015-06-01 08:00:00", 24 * 60 * 60 * 1000L),
    // 每天下午9点更新
    EVERY_DAY_PM_9("2015-06-01 21:00:00", 24 * 60 * 60 * 1000L),
    // 每天晚上10点更新
    EVERY_DAY_PM_10("2015-06-01 22:00:00", 24 * 60 * 60 * 1000L),
    /** 每周一凌晨0点更新 */
    EVERY_WEEK_AM_0("2015-11-16 00:00:00", 7 * 24 * 60 * 60 * 1000L),
    /** 每周一凌晨5点更新 */
    EVERY_WEEK_AM_5("2015-11-16 05:00:00", 7 * 24 * 60 * 60 * 1000L),
    /** 每周一凌晨8点更新 */
    EVERY_WEEK_AM_8("2015-11-16 08:00:00", 7 * 24 * 60 * 60 * 1000L),
    /** 每周日晚上8点更新 */
    EVERY_WEEK_PM_8("2015-11-15 20:00:00", 7 * 24 * 60 * 60 * 1000L),
    /*
     * 以下 5 个口径原先只存在于外部工程的时间工具里。
     * 2026-11-12 统一到本枚举（用户口径「统一修改并保留一个版本」）：
     * 平台内只留这一个 TimeScope，外部那份不再被引用。
     * 名字与起始时间逐字照抄 —— getTimeScope(name) 按枚举名查找，而枚举名会被配置串引用
     * （TimeFactory.create(str) 走的就是 getTimeScope），改名等于让线上配置解析成 null。
     */
    // 每天早上6点更新
    EVERY_DAY_AM_6("2015-06-01 06:00:00", 24 * 60 * 60 * 1000L),
    /** 每周一凌晨3点更新 */
    EVERY_WEEK_AM_3("2015-11-16 03:00:00", 7 * 24 * 60 * 60 * 1000L),
    /** 每周一凌晨4点更新 */
    EVERY_WEEK_AM_4("2015-11-16 04:00:00", 7 * 24 * 60 * 60 * 1000L),
    /** 每周六凌晨3点更新 */
    EVERY_WEEK_SATURDAY_AM_3("2015-11-14 03:00:00", 7 * 24 * 60 * 60 * 1000L),
    /** 每两周周一凌晨4点更新 */
    EVERY_TWO_WEEK_AM_4("2021-08-30 04:00:00", 14 * 24 * 60 * 60 * 1000L),

    ;

    /**
     * <b>服务器日刷新口径（全服唯一来源）</b>：每天 08:00。
     *
     * <p>凡是「按服务器日算天数 / 算日索引 / 对齐到当天刷新点」的地方都必须调它，
     * <b>不要</b>各自硬编码 08:00 —— 那样改一次刷新时间就要改 N 处，漏一处就变成
     * 「同一天在不同功能里落在不同周期」，而且不报错。
     *
     * <p><b>final</b>：它是口径而不是开关，运行期换掉会让「同一时刻不同代码算出不同周期」；
     * 要换刷新时间请改这个常量指向的枚举项，并在启动期生效。
     */
    public static final TimeScope SERVER_DAILY_REFRESH = EVERY_DAY_AM_8;
    private static final Map<String, TimeScope> nameTimeScope = new HashMap<>();

    static {
        for (TimeScope scope : TimeScope.values()) {
            nameTimeScope.put(scope.name(), scope);
            printTimeScope(scope);
        }
    }

    private final ReentrantLock rollLock = new ReentrantLock();
    private Calendar beginCalendar;// 起始日期
    private volatile long outdateTime;// 下一次时间变更点（DCL 读路径需要 volatile 保证可见性）
    private long duration;// 时长

    private TimeScope(String time, long duration) {
        Preconditions.checkArgument(duration > 0, "duration=%d must > 0!", duration);
        this.beginCalendar = Calendar.getInstance();
        this.beginCalendar.setTime(Dates.parseYMDHMS(time));
        this.duration = duration;
        this.outdateTime = this.beginCalendar.getTimeInMillis() + duration;
        this.checkOutdate();
    }

    private static void printTimeScope(TimeScope scope) {
        MainLogger.defaultLog.info("<TimeScope> timeScope={} preDate={} curTime={} nextTime={}", scope.name(), Dates.formatYMD(scope.getPreBeginDate()),
                Dates.formatYMDHMS(scope.getBeginDateTime()), Dates.formatYMDHMS(new Date(scope.getTimestamp())));
    }

    public static TimeScope getTimeScope(String name) {
        return nameTimeScope.get(name);
    }

    /**
     * 本口径的「时刻部分」（每天几点刷新），用本机时区。
     *
     * <p><b>给谁用</b>：需要「按服务器日算天数 / 算日索引 / 对齐到当天刷新点」的调用方。
     * 它们不应该各自写 {@code LocalTime.of(8, 0)} —— 刷新时间只有这一处来源。
     *
     * <p>返回的是「时:分:秒」，不含日期；周期滚动不会改变它（{@link #checkOutdate()} 只按整周期平移）。
     */
    public java.time.LocalTime getRefreshTimeOfDay() {
        checkOutdate();
        return java.time.LocalTime.of(
                beginCalendar.get(Calendar.HOUR_OF_DAY),
                beginCalendar.get(Calendar.MINUTE),
                beginCalendar.get(Calendar.SECOND));
    }

    /**
     * 今天是星期几(1-7) , 7表示星期日
     *
     * @return
     */
    public int getTodayDayOfWeek() {
        checkOutdate();
        int dayOfweek = beginCalendar.get(Calendar.DAY_OF_WEEK);
        dayOfweek--;
        if (dayOfweek == 0) {
            dayOfweek = 7;
        }
        return dayOfweek;
    }

    public long getDuration() {
        return duration;
    }

    /**
     * 下一次时间变更点（单位毫秒）
     *
     * @return
     */
    public long getTimestamp() {
        checkOutdate();
        return this.outdateTime;
    }

    /**
     * 起始时间
     *
     * @return
     */
    public Date getBeginDateTime() {
        checkOutdate();
        return new Date(this.beginCalendar.getTimeInMillis());
    }

    /**
     * 起始时间的日期（yyyy-MM-dd）
     *
     * @return
     */
    public Date getBeginDate() {
        checkOutdate();
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(this.beginCalendar.getTimeInMillis());
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTime();
    }

    /**
     * 得到前一个起始时间的日期（yyyy-MM-dd）
     *
     * @return
     */
    public Date getPreBeginDate() {
        checkOutdate();
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(this.beginCalendar.getTimeInMillis() - duration);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTime();
    }

    /**
     * 距离下一个时间变更点的时间差（单位秒），范围为(0,duration/1000)
     *
     * @return
     */
    public int getDiffSeconds() {
        long timestamp = getTimestamp();
        long curTime = System.currentTimeMillis();
        long diff = timestamp - curTime;
        if (diff < 0) {// 刚好经过变更点
            diff = duration;
        }
        return Math.max((int) (diff / 1000L), 1);// 至少一秒
    }

    /**
     * 距离下一个时间变更点的时间差（单位秒），范围为(0,duration/1000)
     *
     * @return
     */
    public int getDiffSeconds(int minValue) {
        int calc = getDiffSeconds();
        return calc < minValue ? minValue : calc;
    }

    /**
     * 上一个周期的<b>结束</b>时间点（毫秒）。
     *
     * <p>与 {@link #getPreBeginDate()} 的区别：那个是"上一个周期起点当天的 00:00"，本方法是
     * "本周期起点" —— 也就是上一周期的结束时刻。做"上一周期是否已经结束"这类判断时用本方法，
     * 用日期会丢掉时分秒。
     *
     * <p>与 {@link #getTimestamp()} 的关系恒为 {@code getPreEndTimeMs() == getTimestamp() - getDuration()}；
     * 用例守着这条（两条都先 {@code checkOutdate()}，所以比较的必然是同一个周期）。
     */
    public long getPreEndTimeMs() {
        checkOutdate();
        return outdateTime - duration;
    }

    /**
     * 把一个时间点<b>对齐到本周期的起始时刻</b>（保留日期，时分秒换成枚举定义的时分秒）。
     *
     * <p>规则：时刻早于枚举的起始时分秒时，算<b>前一天</b> —— 因为"本周期"的起点还没到，
     * 该时间点属于上一个周期。这条规则是外部实现的口径，<b>不要"修正"成四舍五入</b>：
     * 刷新时间之前的记录必须落到上一周期，否则跨天统计会多算一天。
     *
     * @param timeMs 任意时间点（毫秒）
     * @return 对齐后的时间点（毫秒），时区与本进程一致
     */
    public long fix2BeginDateTimeMs(long timeMs) {
        Calendar calendar = Calendar.getInstance();
        calendar.setTimeInMillis(timeMs);
        int hour = calendar.get(Calendar.HOUR_OF_DAY);
        calendar.set(Calendar.HOUR_OF_DAY, beginCalendar.get(Calendar.HOUR_OF_DAY));
        calendar.set(Calendar.MINUTE, beginCalendar.get(Calendar.MINUTE));
        calendar.set(Calendar.SECOND, beginCalendar.get(Calendar.SECOND));
        calendar.set(Calendar.MILLISECOND, beginCalendar.get(Calendar.MILLISECOND));
        if (hour < beginCalendar.get(Calendar.HOUR_OF_DAY)) {
            calendar.add(Calendar.DATE, -1);
        }
        return calendar.getTimeInMillis();
    }

    /**
     * 本周期起点的 {@link Calendar}。
     *
     * <p><b>返回的是内部实例，可被改</b>（外部实现就是这样，为了不改行为照搬）。
     * 调用方只能读：谁在上面 {@code set}/{@code add}，谁就改掉了这个枚举单例的"当前周期起点"，
     * 之后所有 {@code getTimestamp()} / {@code getDiffSeconds()} 都会跟着错 ——
     * 而这种错没有任何日志。要改时间请用 {@link #fix2BeginDateTimeMs(long)} 或自己 new 一个 Calendar。
     */
    public Calendar getBeginCalendar() {
        return beginCalendar;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append(name()).append("[beginCalendar=");
        sb.append(Dates.formatYMDHMS(beginCalendar.getTime())).append(", duration=");
        sb.append(duration).append(", outdateTime=");
        sb.append(outdateTime).append("]");
        return sb.toString();
    }

    private void checkOutdate() {
        long curTime = System.currentTimeMillis();
        if (curTime >= this.outdateTime) {
            rollLock.lock();
            try {
                curTime = System.currentTimeMillis();
                if (curTime >= this.outdateTime) {
                    long integralMultiDuration = (curTime - this.beginCalendar.getTimeInMillis()) / duration * duration;
                    this.beginCalendar.setTimeInMillis(this.beginCalendar.getTimeInMillis() + integralMultiDuration);
                    this.outdateTime = this.beginCalendar.getTimeInMillis() + duration;
                }
            } finally {
                rollLock.unlock();
            }
        }
    }
}
