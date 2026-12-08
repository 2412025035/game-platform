package com.zyd.game.misc.warzone.placement;

/**
 * 未显式指定的逻辑战区怎么自动铺到节点上。
 *
 * <p><b>两种模式的差别是「装载顺序」而不是「算法好坏」</b>：
 * <ul>
 *   <li>{@link #CONTIGUOUS_PACK} 按组号顺延装填，一台装满再换下一台 ——
 *       结果与「运维脑子里那张表」一致（1~100 服在第一台），便于对账与人工排查；</li>
 *   <li>{@link #WEIGHTED_BALANCE} 按权重摊平 —— 节点配置不同（新机器更好）时用它，
 *       代价是落地结果不再能一眼看出来。</li>
 * </ul>
 * 两者都必须确定性：同样的输入（含节点入参顺序不同）算出同样的结果，
 * 否则两个进程会对同一期给出两套承载方案。
 */
public enum AutoPlacementStrategy {

    /** 连续打包：按组号升序往池内节点装填，受每组节点容量上限约束，装满顺延下一台。 */
    CONTIGUOUS_PACK,

    /** 按节点权重均衡：选择「已分配区服数 / 权重」最小且未超上限的节点。 */
    WEIGHTED_BALANCE
}
