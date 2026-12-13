package com.zyd.game.misc.node;

/**
 * 节点的<b>运行状态</b>(跨角色通用)。
 *
 * <p>与「没注册过」是两件事:没注册的节点查不到;{@link #DOWN} 的节点能查到,
 * 用来回答「为什么这台没被用上」。
 */
public enum NodeStatus {

    /** 可用:接受新业务。 */
    UP,

    /** 排空中:不再接新业务,已有工作仍在收尾。 */
    DRAINING,

    /** 不可用:登记在目录里但不参与计算。 */
    DOWN
}
