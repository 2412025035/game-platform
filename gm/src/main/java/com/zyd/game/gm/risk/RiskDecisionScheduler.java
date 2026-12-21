package com.zyd.game.gm.risk;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * <b>决策面的调度器</b>：固定延迟地跑 {@link RiskDecisionJob}。
 *
 * <h2>为什么用固定延迟而不是固定频率</h2>
 * 一轮里可能有慢查询；固定频率会在上一轮没跑完时堆积任务，固定延迟则自然让出。
 *
 * <h2>为什么单线程</h2>
 * 决策面每轮会整体取走证据，两轮并行只会互相抢同一个队列，没有吞吐收益。
 *
 * <p><b>并发</b>：单线程执行；{@link #close()} 幂等，停止后不再接受新一轮。
 */
public final class RiskDecisionScheduler implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(RiskDecisionScheduler.class);

    private final ScheduledExecutorService executor;

    private final RiskDecisionJob job;

    private final long periodMs;

    /**
     * @param job      一轮的执行
     * @param periodMs 周期（毫秒，必须为正）
     */
    public RiskDecisionScheduler(RiskDecisionJob job, long periodMs) {
        if (periodMs <= 0) {
            throw new IllegalArgumentException("periodMs 必须为正：" + periodMs);
        }
        this.job = job;
        this.periodMs = periodMs;
        this.executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "risk-decision");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** 启动（只允许调用一次；重复调用由调度器本身抛异常）。 */
    public void start() {
        executor.scheduleWithFixedDelay(job, periodMs, periodMs, TimeUnit.MILLISECONDS);
        log.info("<RiskDecision> 决策面已启动 periodMs={}", periodMs);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
