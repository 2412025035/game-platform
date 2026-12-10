package com.zyd.game.gameserver.scheduler;

import java.util.concurrent.TimeUnit;

/**
 * 一次调度注册的<b>全部参数</b>：任务体、调度方式、延迟、周期、时间单位、任务类型。
 *
 * <p><b>定位</b>：替换外部 {@code JobContext}。字段语义与它一致：
 * <ul>
 *   <li>{@code delay}：注册后延迟多久开始（{@link ScheduleType#Once} 时就是唯一一次执行的时间）；</li>
 *   <li>{@code period}：周期任务的两轮间隔（{@link ScheduleType#Once} 时忽略）；</li>
 *   <li>{@code jobType}：监控聚合用的任务类型；{@code String} 时原样用作键，
 *       否则按「类简名（匿名类用全名）-调度类型-delay-period-时间单位」生成
 *       （与外部实现逐字一致，改格式会让监控历史曲线断成两段）。</li>
 * </ul>
 *
 * <p><b>并发</b>：不可变（字段 final），可安全共享。
 */
public final class JobContext {

    public final Runnable runnable;

    public final ScheduleType scheduleType;

    public final long delay;

    public final long period;

    public final TimeUnit timeUnit;

    /** 任务类型：{@code String} 或任意对象（用于监控聚合）。 */
    public final Object jobType;

    public JobContext(Runnable runnable, ScheduleType scheduleType, long delay, long period, TimeUnit timeUnit) {
        // 5 参构造的 jobType 是 null（不是占位字符串）：监控会按「类名-调度类型-delay-period-单位」
        // 生成键。外部实现同此 —— 置成 "normal" 会让所有 5 参任务在监控上聚成一条曲线。
        this(runnable, scheduleType, delay, period, timeUnit, (Object) null);
    }

    public JobContext(Runnable runnable, ScheduleType scheduleType, long delay, long period, TimeUnit timeUnit,
                      String jobType) {
        this(runnable, scheduleType, delay, period, timeUnit, (Object) jobType);
    }

    public JobContext(Runnable runnable, ScheduleType scheduleType, long delay, long period, TimeUnit timeUnit,
                      Object jobType) {
        if (runnable == null) {
            throw new IllegalArgumentException("<JobContext> runnable 不能为 null");
        }
        if (scheduleType == null) {
            throw new IllegalArgumentException("<JobContext> scheduleType 不能为 null");
        }
        if (timeUnit == null) {
            throw new IllegalArgumentException("<JobContext> timeUnit 不能为 null");
        }
        this.runnable = runnable;
        this.scheduleType = scheduleType;
        this.delay = delay;
        this.period = period;
        this.timeUnit = timeUnit;
        this.jobType = jobType;
    }

    /** 任务类型字符串（{@code String} 原样返回，其余按约定生成）。 */
    public String getJobType() {
        if (jobType instanceof String) {
            return (String) jobType;
        }
        if (jobType == null) {
            return "unknown";
        }
        Class<?> clazz = jobType.getClass();
        String name = clazz.isAnonymousClass() ? clazz.getName() : clazz.getSimpleName();
        return name + '-' + scheduleType + '-' + delay + '-' + period + '-' + timeUnit.name();
    }
}
