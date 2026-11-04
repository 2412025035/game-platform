package com.zyd.game.actor.pool;

/**
 * Actor 消息重要级别。我只让语义影响一件事：跨 actor 调度时谁先进 ready 队列。
 * <p>
 * 语义只影响一件事：<b>跨 actor 调度优先级</b>（关键消息的 mailbox 会被放进 ready 队列头部）；
 * 同一 actor 内部始终按 FIFO 执行。关闭阶段"是否可丢"由 {@link ActorShutdownDisposition} 决定，
 * 与级别无关 —— 两者分开正是为了不让"重要"与"可丢"互相暗示。
 */
public enum ActorMessageLevel {
    /**
     * 关键消息。我把它设成默认级别：资产与核心状态变更不该被"顺手降级"。
     */
    CRITICAL,
    /**
     * 非关键消息。我留给通知、刷新这类可降级的操作，它们让出优先级不会伤到业务。
     */
    NON_CRITICAL;

    /**
     * 归一化：我把 {@code null} 视为 {@link #CRITICAL}（与 {@link ActorTask#level()} / {@link ActorMessage#level()}
     * 的默认值保持一致）。
     * <p>
     * 为什么不默认成 NON_CRITICAL：级别决定<b>跨 actor 调度优先级</b>（关键消息的邮箱插 ready 队列头部）。
     * 若把"业务没表态"降级成非关键，就会出现"接口默认关键、显式 null 却变非关键"的沉默降级 ——
     * 与接口默认值相反的默认是 bug 温床。缺省时按关键处理，最坏只是少一点优先级优化。
     */
    public static ActorMessageLevel normalize(ActorMessageLevel level) {
        return level == null ? CRITICAL : level;
    }
}