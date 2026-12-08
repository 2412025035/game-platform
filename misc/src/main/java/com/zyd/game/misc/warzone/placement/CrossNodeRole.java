package com.zyd.game.misc.warzone.placement;

/**
 * 跨服节点的<b>角色</b>：决定它是否参与常规自动分片。
 *
 * <p>{@link #STANDBY} 永远不参与自动分片（即使它在池里、健康、权重很高）——
 * 它只在故障接管或运维手工切主时被指派。把备节点混进自动分配，
 * 会让「备机已经被业务写满」成为下一次故障时才发现的问题。
 */
public enum CrossNodeRole {

    /** 常规承载节点：参与自动分片。 */
    PRIMARY,

    /** 备用节点：只在故障接管 / 手工切主时被指派，从不参与自动分片。 */
    STANDBY
}
