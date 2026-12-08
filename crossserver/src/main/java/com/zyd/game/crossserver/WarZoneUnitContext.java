package com.zyd.game.crossserver;

import java.util.List;
import java.util.Objects;

/**
 * 创建一个逻辑战区单元时给业务的上下文。
 *
 * <p><b>为什么把 {@code ownerEpoch} 交给业务</b>：业务写库要带代次条件（{@code AND OwnerEpoch <= ?}），
 * 才能在「自己被切走之后仍有迟到写包」时被数据库拒绝。框架不替业务拼 SQL，但必须把栅栏令牌递到手里。
 *
 * @param purpose         用途
 * @param snapshotVersion 战区快照版本
 * @param groupIndex      组号
 * @param zoneIds         该组的成员区服（升序、不可变）
 * @param ownerEpoch      当前代次
 * @param lifecycle       生命周期类型
 */
public record WarZoneUnitContext(String purpose, long snapshotVersion, int groupIndex, List<Integer> zoneIds,
                                 long ownerEpoch, FeatureLifecycleType lifecycle) {

    public WarZoneUnitContext {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(zoneIds, "zoneIds");
        Objects.requireNonNull(lifecycle, "lifecycle");
        if (purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        if (snapshotVersion <= 0) {
            throw new IllegalArgumentException("snapshotVersion 必须为正：" + snapshotVersion);
        }
        if (groupIndex < 0) {
            throw new IllegalArgumentException("groupIndex 不能为负：" + groupIndex);
        }
        if (ownerEpoch <= 0) {
            throw new IllegalArgumentException("ownerEpoch 必须为正：" + ownerEpoch);
        }
        zoneIds = List.copyOf(zoneIds);
    }

    /** 同一个逻辑战区的定位串（日志与 ActorKey 使用）。 */
    public String shardId() {
        return purpose + "@v" + snapshotVersion + "#" + groupIndex;
    }
}
