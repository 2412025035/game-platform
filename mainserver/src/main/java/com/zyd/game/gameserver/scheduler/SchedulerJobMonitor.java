package com.zyd.game.gameserver.scheduler;

import com.zyd.game.gameserver.monitor.EngineCounterSink;

/**
 * <b>调度器监控</b>：给每个 job 记四类指标（提交数 / 完成数 / 执行耗时 / 异步延迟）。
 *
 * <p><b>为什么自己实现而不是用外部那套调度监控</b>：
 * 那套实现把计数直接打到外部的监控门面上，于是<b>调度器模块编译期就要依赖那套外部构件</b>。
 * 它做的事其实只有"四个计数 + 一个时间差"，自己实现一遍就能把那条依赖去掉（用户 2026-11-13 的口径：
 * 不能搬的依赖换一种实现方式）。
 *
 * <p><b>指标键<b>逐字保留</b></b>（{@code SchedulerStatus} / {@code SubmitTaskNum} /
 * {@code FinishedTaskNum} / {@code RunningTaskCostTimeNS} / {@code TaskAsyncDelayTimeNS}）：
 * 它们已经出现在监控面板与历史数据里，改名等于让面板变成空白，而那种空白看起来像"没有任务"。
 *
 * <p><b>异常语义</b>：计数走 {@link CounterSink}，默认实现 {@link EngineCounterSink} 失败只告警一次并丢弃 ——
 * 监控不可用不能让调度停摆。
 *
 * <p><b>并发</b>：无可变状态（{@code schedulerName} / {@code sink} 是 final），可被多个调度线程共享。
 */
final class SchedulerJobMonitor implements ScheduleMonitor {

    /** 指标一级键；与外部实现一致，别改。 */
    static final String KEY_SCHEDULER_STATUS = "SchedulerStatus";

    /**
     * 计数出口。默认是 {@link EngineCounterSink}；用例注入记录器，从而能断言"记了什么键、什么顺序"，
     * 而不必去 mock 引擎的监控门面。
     */
    interface CounterSink {

        void increaseCounter(long increment, Object... keys);
    }

    /** 指标类型；与外部实现一致，别改。 */
    enum Metric {
        SUBMIT_TASK_NUM("SubmitTaskNum"),
        FINISHED_TASK_NUM("FinishedTaskNum"),
        RUNNING_TASK_COST_TIME_NS("RunningTaskCostTimeNS"),
        TASK_ASYNC_DELAY_TIME_NS("TaskAsyncDelayTimeNS"),
        ;

        private final String key;

        Metric(String key) {
            this.key = key;
        }

        String key() {
            return key;
        }
    }

    private final String schedulerName;

    private final CounterSink sink;

    SchedulerJobMonitor(String schedulerName) {
        this(schedulerName, EngineCounterSink.INSTANCE::increaseCounter);
    }

    SchedulerJobMonitor(String schedulerName, CounterSink sink) {
        this.schedulerName = schedulerName;
        this.sink = sink;
    }

    String schedulerName() {
        return schedulerName;
    }

    /** 记一次计数：键顺序是 {@code (SchedulerStatus, schedulerName, jobType, metric)}，与外部实现一致。 */
    void count(long increment, SchedulerJobMonitorContext context, Metric metric) {
        sink.increaseCounter(increment, KEY_SCHEDULER_STATUS, schedulerName, context.getJobType(), metric.key());
    }

    @Override
    public void beforeJobRegister(ScheduleMonitorContext context) {
        asOurContext(context).onBeforeRegister(this);
    }

    @Override
    public void afterJobRegister(ScheduleMonitorContext context) {
        asOurContext(context).onAfterRegister(this);
    }

    @Override
    public void beforeJobRun(ScheduleMonitorContext context) {
        asOurContext(context).onBeforeRun(this);
    }

    @Override
    public void afterJobRun(ScheduleMonitorContext context) {
        asOurContext(context).onAfterRun(this);
    }

    /**
     * 上下文必须是本包造的（{@link SchedulerMonitorContextFactory}）。
     *
     * <p>类型不对时<b>抛</b>而不是静默跳过：那说明有人把别的 creator 配了进来，
     * 继续跑只会得到"指标全是 0"这种看起来正常的结果。
     */
    private static SchedulerJobMonitorContext asOurContext(ScheduleMonitorContext context) {
        if (!(context instanceof SchedulerJobMonitorContext)) {
            throw new IllegalStateException("<SchedulerJobMonitor> 上下文类型不匹配：期望 "
                    + SchedulerJobMonitorContext.class.getName() + "，实际 "
                    + (context == null ? "null" : context.getClass().getName())
                    + "（检查 MonitoredScheduleManagement 是否用了 SchedulerMonitorContextFactory）");
        }
        return (SchedulerJobMonitorContext) context;
    }
}