package com.zyd.game.misc.warzone.placement;

/**
 * 控制面给跨服节点的<b>指令</b>：续租结果除了「给没给」还要说「接下来做什么」。
 *
 * <p><b>为什么 {@link #DRAIN} 与 {@link #FENCE} 分开</b>：两者都要求节点停止接新请求，
 * 但处置不同 —— {@code DRAIN} 是「刷完库上报，别丢数据」；{@code FENCE} 是
 * 「你已经被判失联，立刻停写」（这时即使刷库也可能写脏新主的数据，必须停）。
 * 折成一条会让节点在已经被切走之后仍然继续刷库。
 */
public enum LeaseDirective {

    /** 继续正常服务。 */
    NONE,

    /** 进入排空：停接新请求 → 排空 Actor → 刷库 → 上报 {@code ReportShardFlushed}。 */
    DRAIN,

    /** 立刻自裁：拒绝一切请求并停止刷库（代次已被他人推进）。 */
    FENCE
}
