package com.zyd.game.gameserver.scheduler;

/**
 * <b>一次 job 的监控上下文</b>：记住"注册完成时刻"与"开始执行时刻"，据此算延迟与耗时。
 *
 * <p><b>两个时间差分别是什么</b>：
 * <ul>
 *   <li><b>异步延迟</b>（{@code TaskAsyncDelayTimeNS}）= 真正开始执行 − 计划开始时刻。
 *       它回答"调度器有没有被前面慢任务阻塞"；一次性任务每次都记，
 *       周期任务<b>只记第一次</b>（之后的时间差里混着"上一轮跑完到现在"的等待，没有诊断价值）；</li>
 *   <li><b>执行耗时</b>（{@code RunningTaskCostTimeNS}）= 结束 − 开始。它回答"哪个 job 在变慢"。</li>
 * </ul>
 *
 * <p><b>为什么计划开始时刻要加 delay</b>：{@code JobContext.delay} 是"提交后延迟多久开始"，
 * 所以"计划开始"= 注册完成时刻 + delay。少加这一项，一次性任务的延迟会恒为负（永远提前）。
 *
 * <p><b>并发</b>：一个上下文对应一次注册，只被该 job 的调度线程读写；字段用 {@code volatile}
 * 是为了让"注册线程写、执行线程读"这条路径可见。
 */
final class SchedulerJobMonitorContext extends ScheduleMonitorContext {

    /** 已消费过"首次延迟"的标记。 */
    private static final long CONSUMED = Long.MIN_VALUE;

    private final boolean once;

    private final long delayNs;

    private volatile long firstScheduleDelayNs;

    private volatile long startExecuteTimeNs;

    /**
     * @param jobContext 调度器给的任务描述（jobType / delay / period / scheduleType）
     */
    SchedulerJobMonitorContext(JobContext jobContext) {
        super(generateJobType(jobContext));
        this.once = jobContext.scheduleType == ScheduleType.Once;
        this.delayNs = jobContext.timeUnit.toNanos(Math.max(0L, jobContext.delay));
        this.firstScheduleDelayNs = delayNs;
    }

    @Override
    protected void setRegisterFinish() {
        // 计划开始 = 注册完成 + delay。一次性任务与周期任务的公式相同（外部实现也如此）。
        this.registerFinishTimeNS = System.nanoTime() + delayNs;
    }

    void onBeforeRegister(SchedulerJobMonitor monitor) {
        // 外部实现这里是空实现：注册阶段没有可记的指标。
    }

    void onAfterRegister(SchedulerJobMonitor monitor) {
        monitor.count(1, this, SchedulerJobMonitor.Metric.SUBMIT_TASK_NUM);
    }

    void onBeforeRun(SchedulerJobMonitor monitor) {
        long now = System.nanoTime();
        // 计划开始时刻未设置（0）时**不记**异步延迟：nanoTime 的原点在 Windows 上是开机时刻，
        // 记出来会是一个「很大的数」而不是「没测到」。正常情况下 MonitoredScheduleManagement
        // 在注册前就设好它；这里防的是将来有人换了注册路径（静默报错比不报更难查）。
        long plannedStart = getRegisterFinishTimeNS();
        if (once) {
            if (plannedStart != 0L) {
                monitor.count(now - plannedStart, this, SchedulerJobMonitor.Metric.TASK_ASYNC_DELAY_TIME_NS);
            }
        } else if (firstScheduleDelayNs != CONSUMED) {
            firstScheduleDelayNs = CONSUMED;
            if (plannedStart != 0L) {
                monitor.count(now - plannedStart, this, SchedulerJobMonitor.Metric.TASK_ASYNC_DELAY_TIME_NS);
            }
        }
        this.startExecuteTimeNs = now;
    }

    void onAfterRun(SchedulerJobMonitor monitor) {
        monitor.count(1, this, SchedulerJobMonitor.Metric.FINISHED_TASK_NUM);
        monitor.count(System.nanoTime() - startExecuteTimeNs, this,
                SchedulerJobMonitor.Metric.RUNNING_TASK_COST_TIME_NS);
    }

    /**
     * 生成 jobType：{@code 类名-调度类型-delay-period-时间单位}。
     *
     * <p>与外部实现逐字一致（含"匿名类用全名、其它用简单名"这条）。改格式等于让监控面板上的
     * 历史曲线断成两段 —— 旧键再也匹配不到，而面板不会报错，只会显示"最近没有数据"。
     */
    private static String generateJobType(JobContext jobContext) {
        Object jobType = jobContext.jobType;
        if (jobType instanceof String) {
            return (String) jobType;
        }
        String fromClazzName;
        if (jobType == null) {
            fromClazzName = "unknown";
        } else {
            Class<?> clazz = jobType.getClass();
            fromClazzName = clazz.isAnonymousClass() ? clazz.getName() : clazz.getSimpleName();
        }
        return fromClazzName + '-' + jobContext.scheduleType + '-' + jobContext.delay + '-'
                + jobContext.period + '-' + jobContext.timeUnit.name();
    }
}