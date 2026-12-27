package com.zyd.game.misc.warzone.lease;

/**
 * {@code game_unit_lease} 一行（合服单元的权威归属）。
 *
 * @param unitId         合服单元 id（{@code ZoneUnitId}）
 * @param ownerNodeId    当前持有节点 id（{@code OwnerNodeId}）
 * @param ownerEpoch     归属代次（{@code OwnerEpoch}）；每次切主/回滚/强切 +1
 * @param state          状态
 * @param leaseExpireAtMs 租约到期时刻（M1 暂为 0，接入续租后有效）
 * @param updatedAtMs    最近更新时间
 */
public record UnitLease(int unitId, int ownerNodeId, long ownerEpoch, UnitLeaseState state,
                        long leaseExpireAtMs, long updatedAtMs) {

    public UnitLease {
        if (unitId <= 0) {
            throw new IllegalArgumentException("unitId 必须为正：" + unitId);
        }
        if (ownerNodeId < 0) {
            throw new IllegalArgumentException("ownerNodeId 不能为负：" + ownerNodeId);
        }
        if (ownerEpoch < 0) {
            throw new IllegalArgumentException("ownerEpoch 不能为负：" + ownerEpoch);
        }
        if (state == null) {
            throw new IllegalArgumentException("state 不能为空");
        }
    }
}
