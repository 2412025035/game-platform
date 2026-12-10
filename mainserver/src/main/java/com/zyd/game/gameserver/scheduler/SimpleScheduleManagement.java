package com.zyd.game.gameserver.scheduler;

import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;

import com.zyd.game.base.util.Threads;

/**
 * 裸调度器：{@link ScheduledThreadPoolExecutor} + 按 {@link ScheduleType} 分派。
 *
 * <p><b>定位</b>：替换外部 {@code SimpleScheduleManagement}。不挂监控（监控在
 * {@link MonitoredScheduleManagement} 里，组合见 {@link SchedulerFactory}）。
 *
 * <p><b>线程</b>：固定 {@code threadNum} 个平台线程，名字 {@code 前缀-N}。
 * 不用虚拟线程：调度任务通常是长生命周期 + 会做阻塞 IO（写库、发心跳），
 * 平台线程数固定更便于压测归因。
 *
 * <p><b>拒绝策略</b>：默认 {@link ScheduledThreadPoolExecutor} 在关闭后 {@code register} 会抛
 * {@link java.util.concurrent.RejectedExecutionException} —— 这是有意的：关服后还在注册任务，
 * 说明生命周期写错了，应当响亮失败。
 *
 * <p><b>关闭</b>：{@link #shutdown()} = {@code shutdownNow} + 最多等 {@code awaitTerminationMS}；
 * {@link #shutdownGracefully()} = {@code shutdown}（不打断在跑的）+ 最多等同样时长。
 */
public final class SimpleScheduleManagement implements ScheduleManagement {

    private final Logger logger;

    private final int threadNum;

    private final long awaitTerminationMS;

    private final String threadNamePrefix;

    /** 互斥 {@link #start} / {@link #register} / {@link #shutdown} / {@link #shutdownGracefully}。 */
    private final ReentrantLock lifecycleLock = new ReentrantLock();

    private ScheduledThreadPoolExecutor scheduler;

    private SimpleScheduleManagement(Logger logger, int threadNum, long awaitTerminationMS,
                                     String threadNamePrefix) {
        this.logger = logger;
        this.threadNum = threadNum;
        this.awaitTerminationMS = awaitTerminationMS;
        this.threadNamePrefix = threadNamePrefix;
    }

    public static SimpleScheduleManagement create(Logger logger, int threadNum, String threadNamePrefix) {
        return new SimpleScheduleManagement(logger, threadNum, 5000L, threadNamePrefix);
    }

    public static SimpleScheduleManagement create(Logger logger, int threadNum, long awaitTerminationMS,
                                                  String threadNamePrefix) {
        return new SimpleScheduleManagement(logger, threadNum, awaitTerminationMS, threadNamePrefix);
    }

    @Override
    public void start() {
        lifecycleLock.lock();
        try {
            if (scheduler != null) {
                return;
            }
            ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(threadNum,
                    Threads.namedFactory(threadNamePrefix));
            executor.setRemoveOnCancelPolicy(true);
            scheduler = executor;
        } finally {
            lifecycleLock.unlock();
        }
    }

    @Override
    public void shutdown() {
        lifecycleLock.lock();
        try {
            if (scheduler == null) {
                return;
            }
            List<Runnable> dropped = scheduler.shutdownNow();
            awaitTermination();
            scheduler = null;
            if (!dropped.isEmpty()) {
                logger.warn("<SimpleScheduleManagement> 关闭时丢弃了未执行的调度任务：prefix={} count={}",
                        threadNamePrefix, dropped.size());
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    @Override
    public void shutdownGracefully() {
        lifecycleLock.lock();
        try {
            if (scheduler == null) {
                return;
            }
            scheduler.shutdown();
            awaitTermination();
            scheduler = null;
        } finally {
            lifecycleLock.unlock();
        }
    }

    @Override
    public Future<?> register(JobContext jobContext) {
        lifecycleLock.lock();
        try {
            if (jobContext == null) {
                throw new IllegalArgumentException("<SimpleScheduleManagement> jobContext 不能为 null");
            }
            if (scheduler == null) {
                start();
            }
            Runnable runnable = jobContext.runnable;
            switch (jobContext.scheduleType) {
                case Once:
                    return scheduler.schedule(runnable, jobContext.delay, jobContext.timeUnit);
                case AtFixedRate:
                    return scheduler.scheduleAtFixedRate(runnable, jobContext.delay, jobContext.period,
                            jobContext.timeUnit);
                case WithFixedDelay:
                    return scheduler.scheduleWithFixedDelay(runnable, jobContext.delay, jobContext.period,
                            jobContext.timeUnit);
                default:
                    throw new IllegalStateException("<SimpleScheduleManagement> 不认识的调度方式："
                            + jobContext.scheduleType);
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    private void awaitTermination() {
        try {
            if (!scheduler.awaitTermination(awaitTerminationMS, TimeUnit.MILLISECONDS)) {
                logger.warn("<SimpleScheduleManagement> 关闭等待超时，仍有任务在跑：prefix={} timeoutMS={}",
                        threadNamePrefix, awaitTerminationMS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.warn("<SimpleScheduleManagement> 关闭等待被中断：prefix={}", threadNamePrefix, e);
        }
    }
}
