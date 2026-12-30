package com.zyd.game.gameserver.scheduler;

import java.util.concurrent.Future;

import org.slf4j.Logger;

/**
 * 带监控的调度器：把 {@link ScheduleMonitor} 的四个钩子包在裸调度器外面。
 *
 * <p><b>为什么监控包在外面而不是写入任务体</b>：注册时就建好上下文（记住「计划开始时刻」），
 * 并在任务体<b>外面</b> try/finally 计时 —— 这样任务自己抛异常也能记到「执行耗时」；
 * 写入任务体里的话异常路径会漏记。
 *
 * <p><b>定位</b>：替换外部 {@code MonitoredScheduleManagement}。
 */
final class MonitoredScheduleManagement implements ScheduleManagement {

    /** 每个注册建一个上下文（实现见 {@link SchedulerMonitorContextFactory}）。 */
    interface ContextCreator {

        ScheduleMonitorContext create(JobContext jobContext);
    }

    private final ScheduleManagement delegate;

    private final ScheduleMonitor monitor;

    private final ContextCreator contextCreator;

    private final Logger logger;

    MonitoredScheduleManagement(ScheduleManagement delegate, ScheduleMonitor monitor,
                                ContextCreator contextCreator, Logger logger) {
        this.delegate = delegate;
        this.monitor = monitor;
        this.contextCreator = contextCreator;
        this.logger = logger;
    }

    @Override
    public void start() {
        delegate.start();
    }

    @Override
    public void shutdown() {
        delegate.shutdown();
    }

    @Override
    public void shutdownGracefully() {
        delegate.shutdownGracefully();
    }

    @Override
    public Future<?> register(JobContext jobContext) {
        ScheduleMonitorContext context = contextCreator.create(jobContext);
        safeMonitor(() -> monitor.beforeJobRegister(context));
        Runnable wrapped = () -> {
            safeMonitor(() -> monitor.beforeJobRun(context));
            try {
                jobContext.runnable.run();
            } catch (Throwable t) {
                context.setThrowable(t);
                throw t;
            } finally {
                safeMonitor(() -> monitor.afterJobRun(context));
            }
        };
        // 先标记「计划开始时刻」，再交给裸调度器注册（2026-11-23 修）：
        // delay=0 的周期任务可能在 register 内部就被调度线程执行，若标记放在 register 之后，
        // 第一次执行读到的是未初始化的 0 —— 异步延迟 = nanoTime - 0 ≈ 机器开机时长
        // （实测 933593692608700ns ≈ 10.8 天），而面板上它看起来只是一个「很大的数」。
        // 代价：计划开始时刻比「真正注册完成」早一次调用的时长（微秒级），可忽略。
        context.setRegisterFinish();
        Future<?> future = delegate.register(new JobContext(wrapped, jobContext.scheduleType, jobContext.delay,
                jobContext.period, jobContext.timeUnit, jobContext.jobType));
        safeMonitor(() -> monitor.afterJobRegister(context));
        return future;
    }

    /** 监控是旁路：钩子抛异常只记录，不能替换业务执行结果或让注册失败。 */
    private void safeMonitor(Runnable hook) {
        try {
            hook.run();
        } catch (Throwable t) {
            if (logger != null) {
                logger.warn("<MonitoredScheduleManagement> 调度监控钩子失败，已忽略", t);
            }
        }
    }
}
