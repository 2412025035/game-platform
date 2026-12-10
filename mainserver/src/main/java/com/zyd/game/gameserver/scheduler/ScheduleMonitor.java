package com.zyd.game.gameserver.scheduler;

import java.util.concurrent.Future;

import org.slf4j.Logger;

/**
 * 调度监控的钩子：注册前后、执行前后各一次。
 *
 * <p><b>定位</b>：替换外部 {@code ScheduleMonitor}。实现是 {@link SchedulerJobMonitor}
 * （记四个计数 + 一个时间差）。
 */
interface ScheduleMonitor {

    void beforeJobRegister(ScheduleMonitorContext context);

    void afterJobRegister(ScheduleMonitorContext context);

    void beforeJobRun(ScheduleMonitorContext context);

    void afterJobRun(ScheduleMonitorContext context);
}
