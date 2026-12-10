package com.zyd.game.gameserver.zone.placement;

/**
 * <b>合服单元的归属状态</b>（P0 只读）。
 *
 * <p><b>当前阶段只读</b>：本枚举先给出控制面（后续接入）与观测出口共用的词汇，
 * 真正推进状态的是 Stop-Flush-Fence-Load 协议。现在没有任何代码会写这些状态，
 * 所以「状态一直是 ACTIVE」是正常现象，不是漏实现；P1a 起登录闸与写闸会<b>读</b>它。
 *
 * <p><b>各状态还能不能接业务</b>（P1 的写闸按这张表判定）：
 * <ul>
 *   <li>{@link #ACTIVE}：唯一允许接新登录与新写入的状态；</li>
 *   <li>{@link #DRAINING}：不再接新登录/新写，已有请求排空并刷库；读仍可继续；</li>
 *   <li>{@link #FLUSHED}：刷库完成、等待控制面推进 epoch；不得再写；</li>
 *   <li>{@link #FENCED}：已确认失去归属（租约过期/被切走），写入与路由都必须拒绝；</li>
 *   <li>{@link #UNKNOWN}：控制面还没给出结论（或节点 id 未回填）；按「没有归属」处理。</li>
 * </ul>
 *
 * <p><b>为什么没有 RELEASED</b>：对外只有「有主 / 无主」两种结论；无主用
 * {@link #FENCED} 加 {@code ownerNodeId=0} 表达，避免多一个只在一处使用的状态。
 *
 * <p><b>并发</b>：枚举不可变，可跨线程共享。
 */
public enum PlacementState {

    ACTIVE,

    DRAINING,

    FLUSHED,

    FENCED,

    UNKNOWN;

    /** 是否允许接新登录与新写入。 */
    public boolean servesNewWork() {
        return this == ACTIVE;
    }

    /**
     * 是否仍可被路由到。
     *
     * <p>排空期间（{@link #DRAINING}）旧主还持有已到达的请求，路由仍指向它；
     * {@link #FLUSHED} 是切换前的最后一个窗口，调用方会收到 {@code MIGRATING} 并可重试。
     * {@link #FENCED} 与 {@link #UNKNOWN} 不再接受任何流量。
     */
    public boolean routable() {
        return this == ACTIVE || this == DRAINING || this == FLUSHED;
    }
}
