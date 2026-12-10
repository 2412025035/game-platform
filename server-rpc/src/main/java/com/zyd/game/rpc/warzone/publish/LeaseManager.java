package com.zyd.game.rpc.warzone.publish;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.misc.warzone.placement.LeaseGrant;
import com.zyd.game.misc.warzone.placement.NodeDirectory;
import com.zyd.game.misc.warzone.placement.PlacementPolicy;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;
import com.zyd.game.rpc.warzone.store.CrossNodeStore;
import com.zyd.game.rpc.warzone.store.PlacementPolicyStore;
import com.zyd.game.rpc.warzone.store.ShardLeaseStore;

/**
 * <b>租约的业务门面</b>：把「申请/续租、优雅切主、应急强切、挑备节点」收在一处。
 *
 * <p><b>为什么挑备节点在这里而不是在存储实现里</b>：存储只回答「谁能写这一行」，
 * 「该让谁接管」是业务口径（先备池、后同池、同池里优先备角色）。把它写进 SQL 会让
 * 口径散在语句里，改一次要改多处。
 *
 * <p><b>为什么应急强切仍然要求 {@code expectedEpoch}</b>：它防止「两个运维同时对同一组切主」时
 * 后一个把前一个刚切好的结果又覆盖掉。force 省略的是「等原主刷库」，不是省略乐观锁。
 *
 * <p><b>并发</b>：无状态，可多线程共享。
 */
public final class LeaseManager {

    private final ShardLeaseStore leases;

    private final PlacementPolicyStore policies;

    private final CrossNodeStore nodes;

    private final long leaseTtlMs;

    public LeaseManager(ShardLeaseStore leases, PlacementPolicyStore policies, CrossNodeStore nodes, long leaseTtlMs) {
        this.leases = Objects.requireNonNull(leases, "leases");
        this.policies = Objects.requireNonNull(policies, "policies");
        this.nodes = Objects.requireNonNull(nodes, "nodes");
        if (leaseTtlMs <= 0) {
            throw new IllegalArgumentException("leaseTtlMs 必须为正：" + leaseTtlMs);
        }
        this.leaseTtlMs = leaseTtlMs;
    }

    public long leaseTtlMs() {
        return leaseTtlMs;
    }

    /** 申请 / 续租（判定顺序见 {@link ShardLeaseStore#acquireOrRenew}）。 */
    public List<LeaseGrant> acquireOrRenew(String nodeId, long generation, List<ShardKey> shards, long nowMs) {
        return leases.acquireOrRenew(nodeId, generation, shards, nowMs, leaseTtlMs);
    }

    /** 手工优雅切主的第一步：把组置为 {@code MIGRATING}，原主据此停写刷库。 */
    public boolean beginSwitchover(ShardKey key, long expectedEpoch, String targetNodeId, long nowMs) {
        Objects.requireNonNull(targetNodeId, "targetNodeId");
        if (!targetNodeIdAvailable(key.purpose(), targetNodeId)) {
            return false;
        }
        return leases.markMigrating(key, expectedEpoch, targetNodeId, nowMs);
    }

    /** 原主上报刷库完成后的交接：代次 +1，目标节点成为新主。 */
    public Optional<ShardLease> completeHandoff(ShardKey key, long expectedEpoch, long nowMs, String stateDigest) {
        return leases.completeHandoff(key, expectedEpoch, nowMs, leaseTtlMs, stateDigest);
    }

    /** 不带摘要的旧写法：等价于 {@code stateDigest=""}。 */
    public Optional<ShardLease> completeHandoff(ShardKey key, long expectedEpoch, long nowMs) {
        return completeHandoff(key, expectedEpoch, nowMs, "");
    }

    /** 交接对账不通过：退回给交接前的持有者（代次再 +1）。 */
    public Optional<ShardLease> revertHandoff(ShardKey key, long expectedEpoch, long nowMs) {
        return leases.revertHandoff(key, expectedEpoch, nowMs, leaseTtlMs);
    }

    /** 手工应急强切：不等原主刷库，直接推进代次并把组交给目标节点。 */
    public Optional<ShardLease> forceSwitchover(ShardKey key, long expectedEpoch, String targetNodeId, long nowMs) {
        Objects.requireNonNull(targetNodeId, "targetNodeId");
        return leases.reassign(key, expectedEpoch, targetNodeId, nowMs, leaseTtlMs, true);
    }

    /** 已过期（超过宽限期）的 ACTIVE 租约。 */
    public List<ShardLease> expired(long nowMs, long graceMs, int limit) {
        return leases.expiredActive(nowMs, graceMs, limit);
    }

    /**
     * 为一个失效的组分挑接管节点（确定性：先备池 STANDBY、后同池 STANDBY、最后同池 PRIMARY）。
     *
     * @return 目标 nodeId；没有可用节点返回空（调用方要告警，不能静默丢弃分片）
     */
    public Optional<String> chooseFailoverTarget(ShardKey key, String currentOwnerId) {
        NodeDirectory directory = nodes.directory();
        Optional<PlacementPolicy> policy = policies.policy(key.purpose());
        if (policy.isEmpty()) {
            return Optional.empty();
        }
        List<CrossNodeInfo> standbyPool = new ArrayList<>();
        List<CrossNodeInfo> inPool = new ArrayList<>();
        for (CrossNodeInfo node : directory.nodes()) {
            if (!node.supports(key.purpose()) || node.status() != CrossNodeStatus.UP
                    || node.nodeId().equals(currentOwnerId)) {
                continue;
            }
            boolean inStandbyPool = !policy.get().standbyPool().isBlank()
                    && node.inPool(policy.get().standbyPool());
            if (inStandbyPool) {
                standbyPool.add(node);
            }
            if (node.inPool(policy.get().nodePool())) {
                inPool.add(node);
            }
        }
        Optional<String> fromStandbyPool = firstStandby(standbyPool);
        if (fromStandbyPool.isPresent()) {
            return fromStandbyPool;
        }
        Optional<String> fromSamePool = firstStandby(inPool);
        if (fromSamePool.isPresent()) {
            return fromSamePool;
        }
        for (CrossNodeInfo node : inPool) {
            if (node.role() == CrossNodeRole.PRIMARY) {
                return Optional.of(node.nodeId());
            }
        }
        return Optional.empty();
    }

    /** 目标节点是否可用于承接（存在、UP、启用该用途）。 */
    public boolean targetNodeIdAvailable(String purpose, String nodeId) {
        return nodes.node(nodeId)
                .filter(node -> node.status() == CrossNodeStatus.UP && node.supports(purpose))
                .isPresent();
    }

    private static Optional<String> firstStandby(List<CrossNodeInfo> candidates) {
        for (CrossNodeInfo node : candidates) {
            if (node.role() == CrossNodeRole.STANDBY) {
                return Optional.of(node.nodeId());
            }
        }
        return Optional.empty();
    }
}
