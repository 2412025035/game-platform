package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLane;
import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorRuntimeConfig;

/**
 * ActorRuntime 构建工厂。统一读取配置并创建 runtime。
 * <p>
 * 与虚拟线程版的唯一执行载体差异：窗口推导或显式配置之后，还要被共享工作线程池大小封顶
 * （见 {@link #capToWorkerPool(int, int)}）；回收与窗口的其余口径保持一致。
 */
public final class ActorRuntimeFactory {
    private static final ActorRuntimeConfig CONFIG = ActorRuntimeConfig.getInstance();

    private ActorRuntimeFactory() {
    }

    /** 创建指定 lane 的 runtime。 */
    static ActorRuntime createRuntime(ActorLane lane) {
        ActorRuntimeConfig.LaneConfig laneConfig = CONFIG.laneConfig(lane);
        ActorLifecyclePolicy policy = ActorRuntimeConfig.resolveLifecyclePolicy(laneConfig);
        int window = resolveWindow(laneConfig, Runtime.getRuntime().availableProcessors());
        return ActorRuntime.create(lane, new ActorRuntimeSettings(
                window,
                laneConfig.maxMessagesPerSchedule(),
                CONFIG.readyQueueCapacity(),
                laneConfig.mailboxCapacity(),
                policy,
                ActorRuntimeDefaults.DEFAULT_MAILBOX_RECYCLER_CHECK_MS,
                defaultRecycleTriggerPolicy()
        ));
    }

    /** 生产默认回收策略；内部测试可直接构造其他触发策略。 */
    static ActorRecycleTriggerPolicy defaultRecycleTriggerPolicy() {
        return ActorRecycleTriggerPolicy.hybridAll(
                ActorRuntimeDefaults.DEFAULT_RECYCLE_COUNT_THRESHOLD,
                ActorRuntimeDefaults.DEFAULT_RECYCLE_COUNT_MIN_GROWTH,
                ActorRuntimeDefaults.DEFAULT_RECYCLE_COUNT_COOLDOWN_MS,
                ActorRuntimeDefaults.DEFAULT_RECYCLE_PRESSURE_PERMIT_PERCENT,
                ActorRuntimeDefaults.DEFAULT_RECYCLE_PRESSURE_READY_QUEUE_PERCENT,
                ActorRuntimeDefaults.DEFAULT_RECYCLE_PRESSURE_COOLDOWN_MS
        );
    }

    /**
     * 窗口推导的唯一入口。先按显式 window 或核数 × windowFactor 求请求值，
     * 再按共享工作线程池大小封顶；封顶时打 WARN，避免把池限制误认为配置未生效。
     */
    public static int resolveWindow(ActorRuntimeConfig.LaneConfig laneConfig, int availableProcessors) {
        boolean autoSized = laneConfig.explicitWindow() <= 0;
        int factor = effectiveWindowFactor(laneConfig);
        int cores = Math.max(1, availableProcessors);
        int requested = resolveMaxConcurrentTasks(
                laneConfig.explicitWindow(), availableProcessors, factor);
        int workerPoolSize = ActorControlPlane.mailboxPoolSize();
        int window = capToWorkerPool(requested, workerPoolSize);
        ActorLog.defaultLog.info(
                "<ActorRuntimeFactory> window resolved, autoSized={}, windowFactor={}, "
                        + "availableProcessors={}, requested={}, workerPoolSize={}, resolved={}",
                autoSized, factor, cores, requested, workerPoolSize, window);
        if (window < requested) {
            ActorLog.defaultLog.warn(
                    "<ActorRuntimeFactory> window capped by shared worker pool, requested={}, "
                            + "workerPoolSize={}, effective={}. Raise Common.sharedWorkerPoolSize to lift "
                            + "this limit (each running mailbox occupies one platform thread).",
                    requested, workerPoolSize, window);
        }
        return window;
    }

    /** 该 lane 的生效推导倍数；显式 window 路径下为 0。 */
    static int effectiveWindowFactor(ActorRuntimeConfig.LaneConfig laneConfig) {
        return laneConfig.windowFactor();
    }

    /**
     * 用共享工作线程池大小给窗口封顶。正在运行的 mailbox 会占住平台线程，
     * 窗口大于池大小会让已占窗口的任务停在池队列里，因此必须截断。
     */
    static int capToWorkerPool(int requested, int workerPoolSize) {
        return Math.max(1, Math.min(requested, Math.max(1, workerPoolSize)));
    }

    /** 解析未按工作池封顶的窗口请求值。 */
    static int resolveMaxConcurrentTasks(
            int explicitWindow,
            int availableProcessors,
            int windowFactor
    ) {
        if (explicitWindow > 0) {
            return explicitWindow;
        }
        int cores = Math.max(1, availableProcessors);
        int factor = Math.max(1, windowFactor);
        return cores * factor;
    }
}
