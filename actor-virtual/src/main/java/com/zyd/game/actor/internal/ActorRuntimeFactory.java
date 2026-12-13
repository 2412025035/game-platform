package com.zyd.game.actor.internal;

import com.zyd.game.actor.ActorLane;
import com.zyd.game.actor.ActorLifecyclePolicy;
import com.zyd.game.actor.ActorLog;
import com.zyd.game.actor.ActorRuntimeConfig;

/**
 * ActorRuntime 构建工厂。统一读取配置并创建 runtime，别处不许自己 new。
 * <p>
 * 生命周期策略来自配置；回收扫描周期与触发阈值属于框架内建稳定性参数，
 * 统一从 {@link ActorRuntimeDefaults} 构建。每个 lane 对应一个独立 runtime。
 */
public final class ActorRuntimeFactory {
    private static final ActorRuntimeConfig CONFIG = ActorRuntimeConfig.getInstance();

    private ActorRuntimeFactory() {
    }

    /**
     * 创建指定 lane 的 runtime。
     */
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

    /**
     * 生产默认回收策略：周期、数量与压力三条通道都保留。
     * <p>
     * 具体阈值不开放 XML 配置；内部测试仍可直接构造 {@link ActorRecycleTriggerPolicy}
     * 覆盖三条通道，不需要经过配置面。
     */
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
     * 窗口推导的唯一入口。显式 window 逐字生效；否则窗口 = 核数 × windowFactor。
     * <p>
     * 不再叠加隐藏的倍数下界：需要更小窗口时，调用方应显式写 window 或把
     * windowFactor 设成符合目标的值。{@code ActorManager} 的 cap 预算也走这里，
     * 保证校验窗口与 runtime 实际窗口同源。
     */
    public static int resolveWindow(ActorRuntimeConfig.LaneConfig laneConfig, int availableProcessors) {
        boolean autoSized = laneConfig.explicitWindow() <= 0;
        int factor = effectiveWindowFactor(laneConfig);
        int cores = Math.max(1, availableProcessors);
        int window = resolveMaxConcurrentTasks(
                laneConfig.explicitWindow(), availableProcessors, factor);
        ActorLog.defaultLog.info(
                "<ActorRuntimeFactory> window resolved, autoSized={}, windowFactor={}, "
                        + "availableProcessors={}, resolved={}",
                autoSized, factor, cores, window);
        return window;
    }

    /**
     * 该 lane 的生效推导倍数。解析期已强制 window 与 windowFactor 二选一，
     * 所以显式 window 路径下 factor 为 0，不参与计算。
     */
    static int effectiveWindowFactor(ActorRuntimeConfig.LaneConfig laneConfig) {
        return laneConfig.windowFactor();
    }

    /**
     * 解析窗口纯函数。显式值 &gt; 0 时原样返回；自动推导使用
     * {@code max(1, availableProcessors) × max(1, windowFactor)}。
     */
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
