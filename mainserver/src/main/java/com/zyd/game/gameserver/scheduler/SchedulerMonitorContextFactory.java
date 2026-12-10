package com.zyd.game.gameserver.scheduler;

/**
 * 把 {@link JobContext} 包装成 {@link SchedulerJobMonitorContext}（每个注册一次）。
 *
 * <p><b>为什么没有"高频任务不监控"的分支</b>：外部实现有一个
 * {@code IHighFrequentlyJobContext} 标记，命中的任务走 NOP 上下文（不记指标）。
 * 平台内<b>一处都没用</b>（实测 grep 0 处），所以这里不搬那个标记 —— 需要时再引入自己的标记接口，
 * 而不是把外部构件里的类型拖进来。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
final class SchedulerMonitorContextFactory implements MonitoredScheduleManagement.ContextCreator {

    @Override
    public ScheduleMonitorContext create(JobContext jobContext) {
        return new SchedulerJobMonitorContext(jobContext);
    }
}