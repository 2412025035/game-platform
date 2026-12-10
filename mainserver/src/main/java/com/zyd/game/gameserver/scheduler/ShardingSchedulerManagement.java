package com.zyd.game.gameserver.scheduler;

import java.util.concurrent.Future;

/**
 * <b>按分片键把作业分发到多个调度器</b>：每个分片一个独立线程池，同一个键总是落在同一个分片。
 *
 * <p><b>为什么要分片</b>：分片调度器由 {@code SchedulerFactory.createShardingMonitorScheduleManagement}
 * 为每个分片建一个单线程调度器 —— 同一个键的作业因此天然串行，不同键之间并行。
 * 用一个多线程池达不到这点：它能保证不并发执行同一个任务实例，但保证不了「同一键的两次提交
 * 一前一后」。
 *
 * <p><b>没有分片键的作业落到第一个分片</b>：它们本来就不要求按某个键串行，
 * 分散到各分片只会让「这个作业到底跑在哪个线程」变得不可预测，排查时更难。
 *
 * <p><b>关闭是逆序的</b>：先关后建的分片。分片之间没有依赖，逆序只是与启动顺序对称，
 * 让日志里「起/停」成对出现，便于对账。
 *
 * <p><b>并发</b>：构造后不可变；{@code register} 会被多个提交线程并发调用，
 * 但只读数组、按取模选下标，不需要加锁。
 */
class ShardingSchedulerManagement implements ScheduleManagement {

    private final ScheduleManagement[] scheduleManagements;

    public ShardingSchedulerManagement(ScheduleManagement[] scheduleManagements) {
        this.scheduleManagements = scheduleManagements;
    }

    @Override
    public void start() {
        for (ScheduleManagement scheduleManagement : scheduleManagements) {
            scheduleManagement.start();
        }
    }

    @Override
    public void shutdown() {
        for (int i = scheduleManagements.length - 1; i >= 0 ; i--) {
            scheduleManagements[i].shutdown();
        }
    }

    @Override
    public void shutdownGracefully() {
        for (int i = scheduleManagements.length - 1; i >= 0 ; i--) {
            scheduleManagements[i].shutdownGracefully();
        }
    }

    @Override
    public Future<?> register(JobContext jobContext) {
        if (!(jobContext.runnable instanceof ShardingRunnable)) {
            return scheduleManagements[0].register(jobContext);
        }
        int index = ((ShardingRunnable) jobContext.runnable).getShardingKey() % scheduleManagements.length;
        return scheduleManagements[index].register(jobContext);
    }

}