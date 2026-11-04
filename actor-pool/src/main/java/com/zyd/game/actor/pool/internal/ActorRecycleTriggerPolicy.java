package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorRecycleTriggerPreset;

/**
 * 回收扫描触发策略（runtime 级）。我把三条通道的阈值与冷却都收在这里，好让预设只决定"开哪条"。
 * <p>
 * 职责边界：
 * - 只决定“什么时候发起一次扫描”；
 * - 不决定“某个 actor 是否可回收”（该职责由 ActorLifecyclePolicy 负责）。
 * <p>
 * 参数下限（构造时统一收敛）：{@code countMinGrowth >= 1}、两个冷却时间 {@code >= 1000ms}、
 * 百分比阈值 clamp 到 {@code [0,100]}。这些下限同时是 {@link ActorRecycleTriggerState}
 * 无锁重试“有界”的前提（冷却期内竞争失败的线程会立即判定为不触发），改动时需同步检查。
 */
public final class ActorRecycleTriggerPolicy {
    /**
     * 触发模式主开关（定时/数量/压力/混合）。我用枚举而不是三个布尔：组合只有这五种，枚举能把非法组合挡在编译期。
     */
    private final ActorRecycleTriggerPreset preset;
    /**
     * 数量触发阈值。我用 0 表示关闭该通道，与"阈值 0 等于没门槛"区分开。
     */
    private final int countThreshold;
    /**
     * 数量触发最小增长量。我要求 >= 1：否则每新建一个 actor 都会触发一次扫描。
     */
    private final int countMinGrowth;
    /**
     * 数量触发冷却时间（毫秒）。我给下限 1000，避免把扫描配成每条消息一次。
     */
    private final long countCooldownMs;
    /**
     * 压力触发阈值：并发许可使用率（百分比）。我把它 clamp 到 0-100，避免配出负阈值。
     */
    private final int pressurePermitUsagePercent;
    /**
     * 压力触发阈值：ready 队列占用率（百分比）。我同样 clamp 到 0-100。
     */
    private final int pressureReadyQueueUsagePercent;
    /**
     * 压力触发冷却时间（毫秒）。我给下限 1000，避免高压期间每来一条消息就扫一次。
     */
    private final long pressureCooldownMs;

    private ActorRecycleTriggerPolicy(
            ActorRecycleTriggerPreset preset,
            int countThreshold,
            int countMinGrowth,
            long countCooldownMs,
            int pressurePermitUsagePercent,
            int pressureReadyQueueUsagePercent,
            long pressureCooldownMs
    ) {
        this.preset = preset;
        this.countThreshold = Math.max(0, countThreshold);
        this.countMinGrowth = Math.max(1, countMinGrowth);
        this.countCooldownMs = Math.max(1_000L, countCooldownMs);
        this.pressurePermitUsagePercent = clampPercent(pressurePermitUsagePercent);
        this.pressureReadyQueueUsagePercent = clampPercent(pressureReadyQueueUsagePercent);
        this.pressureCooldownMs = Math.max(1_000L, pressureCooldownMs);
    }

    static ActorRecycleTriggerPolicy fixedIntervalOnly() {
        // 周期通道专用：数量/压力通道由 preset 关掉，我只让节拍生效。
        return new ActorRecycleTriggerPolicy(ActorRecycleTriggerPreset.FIXED_INTERVAL_ONLY, 0, 1, 1_000L, 100, 100, 1_000L);
    }

    static ActorRecycleTriggerPolicy countThresholdCooldown(int threshold, int minGrowth, long cooldownMs) {
        // 纯数量触发模式：压力通道由 preset 关掉，这里的压力阈值只是占位值。
        return new ActorRecycleTriggerPolicy(ActorRecycleTriggerPreset.COUNT_THRESHOLD_COOLDOWN, threshold, minGrowth, cooldownMs, 100, 100, 1_000L);
    }

    static ActorRecycleTriggerPolicy hybridIntervalAndCount(int threshold, int minGrowth, long cooldownMs) {
        // 周期 + 数量混合：压力通道由 preset 关掉，我只让节拍与数量通道生效。
        return new ActorRecycleTriggerPolicy(ActorRecycleTriggerPreset.HYBRID_INTERVAL_AND_COUNT, threshold, minGrowth, cooldownMs, 100, 100, 1_000L);
    }

    static ActorRecycleTriggerPolicy resourcePressureOnly(int permitUsagePercent, int readyQueueUsagePercent, long cooldownMs) {
        // 纯压力触发模式：数量通道由 preset 关掉，阈值 0 只是占位值。
        return new ActorRecycleTriggerPolicy(
                ActorRecycleTriggerPreset.RESOURCE_PRESSURE_ONLY,
                0,
                1,
                1_000L,
                permitUsagePercent,
                readyQueueUsagePercent,
                cooldownMs
        );
    }

    static ActorRecycleTriggerPolicy hybridAll(
            int threshold,
            int minGrowth,
            long countCooldownMs,
            int permitUsagePercent,
            int readyQueueUsagePercent,
            long pressureCooldownMs
    ) {
        // 全量混合模式：我让周期 tick、数量阈值、压力阈值三条都生效。
        return new ActorRecycleTriggerPolicy(
                ActorRecycleTriggerPreset.HYBRID_ALL,
                threshold,
                minGrowth,
                countCooldownMs,
                permitUsagePercent,
                readyQueueUsagePercent,
                pressureCooldownMs
        );
    }

    /**
     * 按预设与参数构建策略。我要求<b>构造只属于本类</b>：调用方（配置/工厂/单测）不必各自摊开 7 个阈值参数。
     *
     * @param preset             触发模式；{@code null} 时按周期+数量混合
     * @param countThreshold     数量阈值
     * @param countMinGrowth     数量最小增长量
     * @param countCooldownMs    数量冷却时间
     * @param permitUsagePercent 并发许可使用率阈值（百分比）
     * @param queueUsagePercent  ready 队列占用率阈值（百分比）
     * @param pressureCooldownMs 压力冷却时间
     */
    public static ActorRecycleTriggerPolicy of(
            ActorRecycleTriggerPreset preset,
            int countThreshold,
            int countMinGrowth,
            long countCooldownMs,
            int permitUsagePercent,
            int queueUsagePercent,
            long pressureCooldownMs
    ) {
        ActorRecycleTriggerPreset resolved = preset == null ? ActorRecycleTriggerPreset.HYBRID_INTERVAL_AND_COUNT : preset;
        return switch (resolved) {
            case FIXED_INTERVAL_ONLY -> fixedIntervalOnly();
            case COUNT_THRESHOLD_COOLDOWN -> countThresholdCooldown(countThreshold, countMinGrowth, countCooldownMs);
            case HYBRID_INTERVAL_AND_COUNT -> hybridIntervalAndCount(countThreshold, countMinGrowth, countCooldownMs);
            case RESOURCE_PRESSURE_ONLY ->
                    resourcePressureOnly(permitUsagePercent, queueUsagePercent, pressureCooldownMs);
            case HYBRID_ALL -> hybridAll(
                    countThreshold,
                    countMinGrowth,
                    countCooldownMs,
                    permitUsagePercent,
                    queueUsagePercent,
                    pressureCooldownMs
            );
        };
    }

    private static int clampPercent(int percent) {
        if (percent < 0) {
            return 0;
        }
        return Math.min(percent, 100);
    }

    /**
     * 周期 tick 到达时是否触发扫描。我按预设回答，调用方不该自己拼组合。
     */
    boolean shouldTriggerOnTick() {
        return preset.usesTickChannel();
    }

    /**
     * 创建新 actor 后是否触发扫描。我让数量通道在这里生效，而不是无条件扫。
     * <p>
     * 仅数量型策略会在此处触发，且受阈值/冷却/增量门槛约束。
     */
    boolean shouldTriggerOnActorCreated(long nowMillis, long actorCount, ActorRecycleTriggerState state) {
        if (!supportsCountTrigger()) {
            return false;
        }
        return state.tryMarkCountTriggered(nowMillis, actorCount, countThreshold, countMinGrowth, countCooldownMs);
    }

    /**
     * 提交路径上的资源压力判定。我让它只花一次 volatile 读，正常时不触发任何计算。
     */
    boolean shouldTriggerOnResourcePressure(
            long nowMillis,
            int permitUsagePercent,
            int readyQueueUsagePercent,
            ActorRecycleTriggerState state
    ) {
        if (!supportsResourcePressureTrigger()) {
            return false;
        }
        boolean permitPressure = permitUsagePercent >= pressurePermitUsagePercent;
        boolean queuePressure = readyQueueUsagePercent >= pressureReadyQueueUsagePercent;
        if (!permitPressure && !queuePressure) {
            return false;
        }
        return state.tryMarkPressureTriggered(nowMillis, pressureCooldownMs);
    }

    /**
     * 是否可能通过"actor 数量增长"触发扫描。我用它决定"要不要维护 actor 数"。
     * <p>
     * <b>两个条件都要满足</b>：preset 保留了这条通道，<b>且</b>阈值 &gt; 0。
     * 后者是刻意的：{@link ActorRecycleTriggerState#tryMarkCountTriggered} 把
     * {@code threshold <= 0} 当作"关闭该通道"，字段注释也是这么写的 ——
     * 若这里只看 preset，就会出现"启动判定认为通道启用、实际判定永远返回 false"的两套口径
     * （生产默认 {@code recycleCountTriggerThreshold=0}，正好落在这个组合上）。
     */
    boolean supportsCountTrigger() {
        return preset.usesCountChannel() && countThreshold > 0;
    }

    /**
     * 是否支持资源压力触发扫描。我用它决定"提交热路径要不要做压力探针"。
     * <p>
     * 只看 preset，<b>不</b>看阈值：压力阈值的 {@code 100} 不是"关闭"而是
     * "只在完全饱和时触发"（{@code permitUsagePercent >= 100} 确实会发生），
     * 所以压力通道的"关掉"只能由 preset 表达。
     */
    boolean supportsResourcePressureTrigger() {
        return preset.usesPressureChannel();
    }
}