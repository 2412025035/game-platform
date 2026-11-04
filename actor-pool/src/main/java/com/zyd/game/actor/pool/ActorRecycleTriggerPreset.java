package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ActorRecycleTriggerPolicy;

/**
 * 回收扫描触发预设（runtime 级）。我只让它决定"什么时候发起一次扫描"，
 * 不负责"某个 actor 是否可回收"（那是 {@link ActorLifecyclePolicy} 的事）。
 * <p>
 * 配置写的是<b>常量名</b>（例如 {@code recycleTrigger="HYBRID_ALL"}），与
 * {@link ActorLifecyclePreset} 同一套契约：名字不认识时由 {@code ActorRuntimeConfig}
 * 打 WARN 并回退 {@link #HYBRID_INTERVAL_AND_COUNT}（= 照常周期扫描）——
 * 回退保留是有意的（配错不该让服务起不来），但必须可见：
 * 否则"配错了"与"故意用混合触发"在日志上一模一样。
 * <p>
 * 为什么不再用整型编码（2026-09-24）：编码表要额外维护 {@code code()} /
 * {@code fromCode} / {@code isKnownCode} / {@code knownCodes} 四个成员，
 * 而"有哪些预设"在代码里本来就是 {@link #values()}；改成枚举名后，
 * 配置与代码共用同一套名字，加预设只改一行。
 * <p>
 * <b>"哪条通道开不开"写在本枚举里，而不是写成 {@link ActorRecycleTriggerPolicy} 里的三个 switch</b>
 * （2026-09-24 收敛）：改之前同一个枚举被 {@code shouldTriggerOnTick} /
 * {@code supportsCountTrigger} / {@code supportsResourcePressureTrigger} 各判一遍，
 * 加一个预设要同时改三处 —— 漏掉一处的表现是<b>静默的</b>（例如漏在
 * {@code supportsCountTrigger} 里，新预设的数量通道永远不触发，日志上没有任何痕迹）。
 * 现在三个布尔是构造参数：加预设时编译器会逼着写全三个通道。
 */
public enum ActorRecycleTriggerPreset {
    /**
     * 仅按固定周期扫描。我把节拍交给 {@code mailboxRecyclerCheckMs}，这里只管"要不要这条通道"。
     */
    FIXED_INTERVAL_ONLY(true, false, false),
    /**
     * 仅按数量阈值触发。我保留"没有周期节拍"这一条：阈值型要的是"忙时快扫、闲时完全不扫"。
     */
    COUNT_THRESHOLD_COOLDOWN(false, true, false),
    /**
     * 周期 + 数量阈值。我把它设成默认：两种通道各自覆盖对方的盲区。
     */
    HYBRID_INTERVAL_AND_COUNT(true, true, false),
    /**
     * 仅按资源压力触发。我只在"窗口/队列吃紧"时才扫，适合 CPU 紧张的场景。
     */
    RESOURCE_PRESSURE_ONLY(false, false, true),
    /**
     * 周期 + 数量 + 压力（全量）。我把它留给生产：三条通道都开，代价只是多几次判断。
     */
    HYBRID_ALL(true, true, true);

    /**
     * 固定周期节拍通道是否保留。我按预设返回，调用方不该自己拼组合。
     */
    private final boolean tickChannel;
    /**
     * actor 数量增长通道是否保留。我让策略持有阈值，这里只回答"这条通道开不开"。
     */
    private final boolean countChannel;
    /**
     * 资源压力通道是否保留。我按预设回答开关，阈值一律归策略，避免两处各判一次。
     */
    private final boolean pressureChannel;

    ActorRecycleTriggerPreset(boolean tickChannel, boolean countChannel, boolean pressureChannel) {
        this.tickChannel = tickChannel;
        this.countChannel = countChannel;
        this.pressureChannel = pressureChannel;
    }

    /**
     * 周期节拍到达时是否允许扫描。我把它与"要不要立即扫"分开：节拍只决定"到点了能不能扫"。
     */
    public boolean usesTickChannel() {
        return tickChannel;
    }

    /**
     * 是否允许"actor 数量增长"触发扫描。我明确阈值不在这里：它由策略持有，避免两处各判一次。
     */
    public boolean usesCountChannel() {
        return countChannel;
    }

    /**
     * 是否允许"资源压力"触发扫描。我明确阈值由策略持有，这里只回答"允不允许"。
     */
    public boolean usesPressureChannel() {
        return pressureChannel;
    }
}