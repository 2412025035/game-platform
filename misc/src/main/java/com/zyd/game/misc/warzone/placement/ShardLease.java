package com.zyd.game.misc.warzone.placement;

import java.util.Objects;

/**
 * 一条已登记的分片租约：谁在什么时候拥有哪个逻辑战区。
 *
 * <p><b>{@code ownerEpoch} 是防脑裂的唯一依据</b>：业务写库必须带
 * {@code AND OwnerEpoch <= ?}（或等值）条件；旧主迟到的写包会被数据库拒绝，
 * 而「谁是新主」不需要节点之间互相通知。
 *
 * @param purpose        用途
 * @param snapshotVersion 战区快照版本
 * @param groupIndex     组号
 * @param ownerNodeId    当前持有节点
 * @param ownerEpoch     栅栏令牌（必须为正，换主严格 +1）
 * @param state          租约状态
 * @param targetNodeId   交接目标；非 {@link LeaseState#MIGRATING} 时为空串
 * @param leaseExpireAtMs 到期时刻（毫秒）
 */
public record ShardLease(String purpose, long snapshotVersion, int groupIndex, String ownerNodeId,
                         long ownerEpoch, LeaseState state, String targetNodeId, long leaseExpireAtMs) {

    public ShardLease {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(ownerNodeId, "ownerNodeId");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(targetNodeId, "targetNodeId");
        if (ownerNodeId.isBlank()) {
            throw new IllegalArgumentException("ownerNodeId 不能为空");
        }
        if (ownerEpoch <= 0) {
            throw new IllegalArgumentException("ownerEpoch 必须为正：" + ownerEpoch);
        }
    }

    /** 定位三元组。 */
    public ShardKey key() {
        return new ShardKey(purpose, snapshotVersion, groupIndex);
    }

    /** 是否满足「该节点在该代次仍然合法」：请求方用它决定接不接活。 */
    public boolean heldBy(String nodeId, long epoch) {
        return ownerNodeId.equals(nodeId) && ownerEpoch == epoch && state != LeaseState.RELEASED;
    }
}
