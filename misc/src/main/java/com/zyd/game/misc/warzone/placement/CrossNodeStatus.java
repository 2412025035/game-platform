package com.zyd.game.misc.warzone.placement;

/**
 * 跨服节点的<b>运行状态</b>：只有 {@link #UP} 的节点可以承接新的承载分配。
 *
 * <p>{@link #DRAINING} 表示「还活着，但正在把状态刷库并准备交出承载」。
 * 它不能被指派新分片 —— 否则刚分过去就又要搬一次。
 *
 * <p>{@link #DOWN} 表示「不可用」。它与「没注册过」是两件事：
 * 前者能在目录里查到（便于回答「为什么这台没被用上」），后者查不到。
 */
public enum CrossNodeStatus {

    /** 可用：参与承载计算。 */
    UP,

    /** 排空中：不再接新分片，已有分片仍可能在跑。 */
    DRAINING,

    /** 不可用：不参与承载计算，但仍然登记在目录里。 */
    DOWN
}
