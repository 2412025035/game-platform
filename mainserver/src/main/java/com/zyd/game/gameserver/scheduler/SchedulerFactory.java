package com.zyd.game.gameserver.scheduler;

import org.slf4j.Logger;

/**
 * <b>调度器的装配</b>：裸调度器 + 我们自己的监控包装（{@link SchedulerJobMonitor}）。
 *
 * <p><b>为什么不用外部那套调度监控</b>：
 * 它把计数直接打到外部的监控门面上，于是<b>整个 scheduler 包编译期就要依赖那套外部构件</b>。
 * 它做的事只有"四个计数 + 一个时间差"，自己实现一遍（{@link SchedulerJobMonitor}）就能把依赖去掉，
 * 且指标键逐字保留，监控面板不受影响。
 *
 * <p><b>为什么监控要包在裸调度器外面而不是写入任务体里</b>：{@link MonitoredScheduleManagement}
 * 在 {@code register} 时就建好上下文（记住"计划开始时刻"），并在任务体外面 try/finally 计时 ——
 * 这样任务自己抛异常也能记到"执行耗时"，而写入任务体里的话异常路径会漏记。
 *
 * <p><b>分片调度器</b>：每个分片一个独立调度器 + 一个独立的监控包装，但<b>共用一个 schedulerName</b> ——
 * 指标按 {@code (schedulerName, jobType)} 聚合，分片号不该成为维度（否则同一任务会被拆成 N 条曲线）。
 */
public class SchedulerFactory {

    private SchedulerFactory() {
    }

    public static ScheduleManagement createMonitorScheduleManagement(Logger logger, int threadNum,
                                                                        String threadNamePrefix, String schedulerName) {
        return new MonitoredScheduleManagement(
                SimpleScheduleManagement.create(logger, threadNum, threadNamePrefix),
                new SchedulerJobMonitor(schedulerName),
                new SchedulerMonitorContextFactory(),
                logger);
    }

    public static ScheduleManagement createShardingMonitorScheduleManagement(Logger logger, int threadNum,
                                                                                String threadNamePrefix, String schedulerName) {
        ScheduleManagement[] scheduleManagements = new ScheduleManagement[threadNum];
        for (int i = 0; i < threadNum; i++) {
            scheduleManagements[i] = new MonitoredScheduleManagement(
                    SimpleScheduleManagement.create(logger, 1, String.format(threadNamePrefix, i)),
                    new SchedulerJobMonitor(schedulerName),
                    new SchedulerMonitorContextFactory(),
                    logger);
        }
        return new ShardingSchedulerManagement(scheduleManagements);
    }
}