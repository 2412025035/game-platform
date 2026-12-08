package com.zyd.game.misc.warzone.placement;

/**
 * 承载计算可能拒绝的原因码。
 *
 * <p><b>为什么与 {@code warzone.ValidationCode} 分开</b>：两者回答的问题不同 ——
 * 前者是「这个组该去哪台机器」，后者是「这些服该不该在一起」。混成一个枚举之后，
 * 调用方没法用「有没有编排问题」和「有没有承载问题」两条线分别告警，
 * 而这两类问题的处置完全不同（前者改规则，后者加机器或改策略）。
 *
 * <p>每个码都必须能指名到<b>组号或节点 id</b> —— 只说「承载失败」的报错等于让人手工比对全表。
 */
public enum PlacementCode {

    /** 策略 purpose 与战区快照 purpose 不一致（拿 A 活动的策略去排 B 活动的快照）。 */
    PURPOSE_MISMATCH,

    /** 上一版承载快照的 snapshotVersion 与本次不一致（跨期沿用会继承错误的代次）。 */
    PREVIOUS_VERSION_MISMATCH,

    /** 节点入参里出现重复的 nodeId（同一 id 两份地址，无法判断该用哪份）。 */
    DUPLICATE_NODE,

    /** 显式指定引用了快照里不存在的组号。 */
    UNKNOWN_GROUP,

    /** 显式指定（或节点目录）里引用了没注册的节点。 */
    UNKNOWN_NODE,

    /** 目标节点存在但状态不是 UP（排空中或已下线）。 */
    PIN_TARGET_UNAVAILABLE,

    /** 目标节点没有声明启用该玩法用途（装错机器）。 */
    CAPABILITY_MISMATCH,

    /** 多条显式指定对同一个组给出不同的目标节点。 */
    CONFLICTING_PIN,

    /** 按区服区间指定时把一个逻辑战区拆成了两半（禁止：整组不可拆）。 */
    GROUP_PLACEMENT_SPLIT,

    /** 池内没有可用的 PRIMARY 节点，但有未固定的组需要自动分配。 */
    NO_ELIGIBLE_NODE,

    /** 池内容量不足以承载全部组（节点数或单机上限不够）。 */
    INSUFFICIENT_CAPACITY
}
