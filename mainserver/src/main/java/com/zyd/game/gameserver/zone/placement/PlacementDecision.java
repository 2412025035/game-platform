package com.zyd.game.gameserver.zone.placement;

/**
 * <b>「这个单元现在能不能接业务」的结论</b>：把 {@link PlacementState} 与「是不是本机」合成一个答案。
 *
 * <p><b>为什么不让调用方自己组合两个条件</b>：登录闸与写闸都要回答同一个问题，而
 * 「状态是 ACTIVE 但 owner 不是我」与「状态是 DRAINING 但 owner 是我」的处置完全不同。
 * 各写一份组合逻辑，迟早会出现「登录放行了、写闸拒绝了」这种自相矛盾的状态。
 *
 * <p><b>四值的含义</b>：
 * <ul>
 *   <li>{@link #ALLOW}：本机在 ACTIVE 下持有，可以接新登录/新写；</li>
 *   <li>{@link #MIGRATING}：本机持有但正在排空/已刷完（{@code DRAINING} / {@code FLUSHED}），
 *       新登录/新写要拒绝，调用方可重试；</li>
 *   <li>{@link #NOT_OWNER}：归属在别的节点，或本机已失权（{@code FENCED}）——
 *       拒绝并让调用方改路由/等切主，<b>不要重试原命令</b>；</li>
 *   <li>{@link #UNKNOWN}：没有该单元的归属记录（P0 静态口径 / 控制面还没结论）——
 *       调用方按接入前的行为处理（通常是放行），不要把它当成拒绝。</li>
 * </ul>
 *
 * <p><b>并发</b>：枚举不可变。
 */
public enum PlacementDecision {

    ALLOW,

    MIGRATING,

    NOT_OWNER,

    UNKNOWN;

    /** 是否允许接新业务。 */
    public boolean allows() {
        return this == ALLOW || this == UNKNOWN;
    }
}
