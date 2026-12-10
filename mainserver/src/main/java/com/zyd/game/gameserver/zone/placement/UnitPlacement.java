package com.zyd.game.gameserver.zone.placement;

import java.util.Objects;

/**
 * <b>一个合服单元的归属</b>：谁在第几代拥有它、当前处于什么状态。
 *
 * <p><b>归属的原子是「服」（合服单元 {@code ZoneResourceId}），不是用户</b>：
 * 同一单元内的区服共享同一份用户库分片，拆到两个进程就会造出两个写者。
 * {@code userId} 只在需要时用来反查「它属于哪个单元」（{@code userId → 原始区号 → 单元}），
 * <b>不</b>为每个用户存一份归属 —— 那既没有意义，也会多出一份必然漂移的状态。
 *
 * <p><b>{@code ZoneResource.NodeId} 是现有的唯一归属字段</b>：P0/P1a 的静态来源直接读它；
 * 后续接控制面时，控制面改的也是「单元归谁」，而不是「用户归谁」。
 *
 * <p><b>{@code ownerEpoch} 是防脑裂的栅栏令牌</b>，不是版本号也不是时间戳：每次所有权变化
 * 必须严格 +1。P0 只读，但字段先按 P1 的语义定义，避免接入控制面时再改一次形状。
 *
 * <p><b>{@code leaseExpireAtMs = Long.MAX_VALUE}</b> 表示「静态归属、不设租约」——
 * P0 从 {@code ZoneResource.NodeId} 推导时就是这个值；接入租约后才会是真实到期时刻。
 *
 * <p><b>并发</b>：不可变 record，可跨线程共享。
 *
 * @param unitId         合服单元 id（必须为正）
 * @param ownerNodeId    当前持有节点 id；{@code 0} = 无主
 * @param ownerEpoch     代次（{@code 0} = 静态/未登记；接入租约后必须为正）
 * @param state          归属状态（不能为 {@code null}）
 * @param leaseExpireAtMs 租约到期时刻（毫秒）；{@code Long.MAX_VALUE} = 不设租约
 */
public record UnitPlacement(int unitId, int ownerNodeId, long ownerEpoch,
                            PlacementState state, long leaseExpireAtMs) {

    public UnitPlacement {
        if (unitId <= 0) {
            throw new IllegalArgumentException("unitId 必须为正：" + unitId);
        }
        if (ownerNodeId < 0) {
            throw new IllegalArgumentException("ownerNodeId 不能为负：" + ownerNodeId + "（unitId=" + unitId + "）");
        }
        if (ownerEpoch < 0) {
            throw new IllegalArgumentException("ownerEpoch 不能为负：" + ownerEpoch + "（unitId=" + unitId + "）");
        }
        Objects.requireNonNull(state, "state");
        if (state.routable() && ownerNodeId <= 0) {
            throw new IllegalArgumentException("状态 " + state + " 必须有 owner（unitId=" + unitId
                    + "）：无主请用 FENCED/UNKNOWN");
        }
        if (leaseExpireAtMs < 0) {
            throw new IllegalArgumentException("leaseExpireAtMs 不能为负：" + leaseExpireAtMs
                    + "（unitId=" + unitId + "；不设租约请用 Long.MAX_VALUE）");
        }
    }

    /** 是否由指定节点在 {@link PlacementState#ACTIVE} 下持有。 */
    public boolean isOwnedBy(int nodeId) {
        return ownerNodeId == nodeId && state == PlacementState.ACTIVE;
    }

    /** 是否可以被路由到：有主且状态允许。 */
    public boolean isRoutable() {
        return ownerNodeId > 0 && state.routable();
    }

    /**
     * 距租约到期的剩余毫秒。
     *
     * @return {@code -1} = 不设租约；{@code 0} = 已到期
     */
    public long leaseRemainingMs(long nowMs) {
        if (leaseExpireAtMs == Long.MAX_VALUE) {
            return -1L;
        }
        return Math.max(0L, leaseExpireAtMs - nowMs);
    }
}
