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
 * @param stateDigest    <b>交接对账摘要</b>：原主刷库完成时算出的状态摘要（空串 = 不对账）。
 *                       新主装载后必须先用它校验自己拿到的状态，一致才接客 —— 见
 *                       {@code WarZoneUnit#onVerifyHandoff}。放在租约上而不是单独一张表，
 *                       是因为它只在「这一代租约有效期内」有意义：换主/回退时必须一起失效。
 */
public record ShardLease(String purpose, long snapshotVersion, int groupIndex, String ownerNodeId,
                         long ownerEpoch, LeaseState state, String targetNodeId, long leaseExpireAtMs,
                         String stateDigest) {

    /** 不带对账摘要的旧写法（绝大多数调用点）：摘要为空 = 不去校验。 */
    public ShardLease(String purpose, long snapshotVersion, int groupIndex, String ownerNodeId, long ownerEpoch,
                      LeaseState state, String targetNodeId, long leaseExpireAtMs) {
        this(purpose, snapshotVersion, groupIndex, ownerNodeId, ownerEpoch, state, targetNodeId, leaseExpireAtMs,
                "");
    }

    public ShardLease {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(ownerNodeId, "ownerNodeId");
        Objects.requireNonNull(state, "state");
        Objects.requireNonNull(targetNodeId, "targetNodeId");
        stateDigest = stateDigest == null ? "" : stateDigest;
        if (ownerNodeId.isBlank()) {
            throw new IllegalArgumentException("ownerNodeId 不能为空");
        }
        if (ownerEpoch <= 0) {
            throw new IllegalArgumentException("ownerEpoch 必须为正：" + ownerEpoch);
        }
    }

    /** 是否有「原主刷库时留下的状态摘要」需要新主对账。 */
    public boolean hasStateDigest() {
        return !stateDigest.isBlank();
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
