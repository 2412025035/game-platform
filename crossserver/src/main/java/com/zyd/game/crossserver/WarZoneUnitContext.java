package com.zyd.game.crossserver;

import java.util.List;
import java.util.Objects;

/**
 * 创建一个逻辑战区单元时给业务的上下文。
 *
 * <p><b>为什么把 {@code ownerEpoch} 交给业务</b>：业务写库要带代次条件（{@code AND OwnerEpoch <= ?}），
 * 才能在「自己被切走之后仍有迟到写包」时被数据库拒绝。框架不替业务拼 SQL，但必须把栅栏令牌递到手里。
 *
 * <p><b>为什么把 {@code gateway} 交给业务</b>：结算 / 发奖 / 实时扣费都要回源到玩家所在的游戏服，
 * 而「往哪发、怎么发」由框架按承载与区服决定。让玩法自己去连游戏服，等于每个玩法各写一份
 * 寻址与重试口径（现已出现过的两种错误：投到错的区服、把超时当成功）。
 *
 * @param purpose         用途
 * @param snapshotVersion 战区快照版本
 * @param groupIndex      组号
 * @param zoneIds         该组的成员区服（升序、不可变）
 * @param ownerEpoch      当前代次
 * @param lifecycle       生命周期类型
 * @param gateway         回源游戏服的三个通道（不会为 null）
 */
public record WarZoneUnitContext(String purpose, long snapshotVersion, int groupIndex, List<Integer> zoneIds,
                                 long ownerEpoch, FeatureLifecycleType lifecycle, GameServerGateway gateway) {

    public WarZoneUnitContext {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(zoneIds, "zoneIds");
        Objects.requireNonNull(lifecycle, "lifecycle");
        Objects.requireNonNull(gateway, "gateway");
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
