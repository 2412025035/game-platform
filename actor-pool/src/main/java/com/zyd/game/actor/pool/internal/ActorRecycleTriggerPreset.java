package com.zyd.game.actor.pool.internal;

/**
 * 回收扫描触发预设（runtime 内部策略）。只决定何时发起扫描，不决定 actor 是否可回收。
 * <p>
 * 三个布尔在构造时写全，避免新增预设时漏改某个通道的 switch。该类型不在导出包，
 * 也不再由 XML 选择；生产默认由 {@link ActorRuntimeFactory#defaultRecycleTriggerPolicy()} 提供，
 * 测试可通过 {@link ActorRecycleTriggerPolicy} 的内部工厂选择不同预设。
 */
public enum ActorRecycleTriggerPreset {
    /** 仅按固定周期扫描。 */
    FIXED_INTERVAL_ONLY(true, false, false),
    /** 仅按数量阈值触发。 */
    COUNT_THRESHOLD_COOLDOWN(false, true, false),
    /** 周期与数量阈值混合。 */
    HYBRID_INTERVAL_AND_COUNT(true, true, false),
    /** 仅按资源压力触发。 */
    RESOURCE_PRESSURE_ONLY(false, false, true),
    /** 周期、数量与压力三条通道全部保留。 */
    HYBRID_ALL(true, true, true);

    private final boolean tickChannel;
    private final boolean countChannel;
    private final boolean pressureChannel;

    ActorRecycleTriggerPreset(boolean tickChannel, boolean countChannel, boolean pressureChannel) {
        this.tickChannel = tickChannel;
        this.countChannel = countChannel;
        this.pressureChannel = pressureChannel;
    }

    /** 周期节拍到达时是否允许扫描。 */
    public boolean usesTickChannel() {
        return tickChannel;
    }

    /** 是否允许 actor 数量增长触发扫描。 */
    public boolean usesCountChannel() {
        return countChannel;
    }

    /** 是否允许资源压力触发扫描。 */
    public boolean usesPressureChannel() {
        return pressureChannel;
    }
}
