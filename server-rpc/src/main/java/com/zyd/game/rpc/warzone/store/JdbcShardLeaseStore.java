package com.zyd.game.rpc.warzone.store;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.Tx;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.CrossNodeRole;
import com.zyd.game.misc.warzone.placement.CrossNodeStatus;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.LeaseDirective;
import com.zyd.game.misc.warzone.placement.LeaseGrant;
import com.zyd.game.misc.warzone.placement.LeaseState;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;

/**
 * 用 JDBC 实现的 {@link ShardLeaseStore}（表 {@code cross_shard_lease}）。
 *
 * <p><b>每一条判定都用 {@code SELECT ... FOR UPDATE}</b>：租约是「谁可以写这个组」的唯一依据，
 * 两个并发续租若都读到「没人持有」，它们会各自认为可以创建 —— 而租约冲突不会在别处报错，
 * 只会表现为两个进程同时刷同一个组的数据。
 *
 * <p><b>只给承载方案指派的节点颁租约</b>（{@code cross_placement_group} 最新版本）：
 * 否则任何注册过的节点都能申请任意组。故障接管改主的方式是「先改方案/租约（控制面），
 * 节点再按新方案续租」，不是让节点自己抢。
 *
 * <p><b>并发</b>：无状态；串行化在数据库侧。
 */
public final class JdbcShardLeaseStore implements ShardLeaseStore {

    private static final String LEASE_COLUMNS = "Purpose, SnapshotVersion, GroupIndex, OwnerNodeId, OwnerEpoch, "
            + "State, TargetNodeId, LeaseExpireAtMs, StateDigest";

    private static final String SQL_LEASE_FOR_UPDATE =
            "SELECT " + LEASE_COLUMNS + " FROM cross_shard_lease "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? AND GroupIndex = ? FOR UPDATE";

    private static final String SQL_INSERT_LEASE =
            "INSERT INTO cross_shard_lease(Purpose, SnapshotVersion, GroupIndex, OwnerNodeId, OwnerEpoch, State, "
                    + "TargetNodeId, LeaseExpireAtMs, StateDigest, UpdatedAtMs) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SQL_SET_LEASE =
            "UPDATE cross_shard_lease SET OwnerNodeId = ?, OwnerEpoch = ?, State = ?, TargetNodeId = ?, "
                    + "LeaseExpireAtMs = ?, StateDigest = ?, UpdatedAtMs = ? "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? AND GroupIndex = ?";

    private static final String SQL_RENEW_LEASE =
            "UPDATE cross_shard_lease SET LeaseExpireAtMs = ?, UpdatedAtMs = ? "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? AND GroupIndex = ?";

    /** 交接时记下原主（对账不通过时回退给它）。 */
    private static final String SQL_SET_PREVIOUS_NODE =
            "UPDATE cross_shard_lease SET PreviousNodeId = ?, UpdatedAtMs = ? "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? AND GroupIndex = ?";

    private static final String SQL_CLEAR_PREVIOUS_NODE =
            "UPDATE cross_shard_lease SET PreviousNodeId = NULL, UpdatedAtMs = ? "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? AND GroupIndex = ?";

    private static final String SQL_PREVIOUS_NODE =
            "SELECT PreviousNodeId FROM cross_shard_lease "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? AND GroupIndex = ?";

    private static final String SQL_EXPIRED =
            "SELECT " + LEASE_COLUMNS + " FROM cross_shard_lease "
                    + "WHERE State = 'ACTIVE' AND LeaseExpireAtMs <= ? ORDER BY LeaseExpireAtMs LIMIT ?";

    private static final String SQL_OF_NODE =
            "SELECT " + LEASE_COLUMNS + " FROM cross_shard_lease WHERE OwnerNodeId = ? "
                    + "AND State IN ('ACTIVE', 'MIGRATING') ORDER BY Purpose, SnapshotVersion, GroupIndex";

    private static final String SQL_NODE =
            "SELECT NodeId, Role, Status, NodePools, EnabledPurposes, Weight, Host, Port, Generation "
                    + "FROM cross_node_registry WHERE NodeId = ?";

    private static final String SQL_PLANNED =
            "SELECT OwnerNodeId, OwnerEpoch FROM cross_placement_group "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? AND GroupIndex = ? "
                    + "ORDER BY PlacementVersion DESC LIMIT 1";

    private final Jdbc jdbc;

    public JdbcShardLeaseStore(DataSource dataSource) {
        this.jdbc = new Jdbc(Objects.requireNonNull(dataSource, "dataSource"));
    }

    // ------------------------------------------------------------------ 申请 / 续租

    @Override
    public List<LeaseGrant> acquireOrRenew(String nodeId, long generation, List<ShardKey> shards, long nowMs,
                                           long leaseTtlMs) {
        Objects.requireNonNull(nodeId, "nodeId");
        Objects.requireNonNull(shards, "shards");
        if (leaseTtlMs <= 0) {
            throw new IllegalArgumentException("leaseTtlMs 必须为正：" + leaseTtlMs);
        }
        return jdbc.inTransaction(tx -> {
            CrossNodeInfo node = loadNode(tx, nodeId);
            List<LeaseGrant> grants = new ArrayList<>(shards.size());
            for (ShardKey key : shards) {
                grants.add(acquireOne(tx, node, nodeId, key, nowMs, leaseTtlMs));
            }
            return List.copyOf(grants);
        });
    }

    private LeaseGrant acquireOne(Tx tx, CrossNodeInfo node, String nodeId, ShardKey key, long nowMs, long ttlMs) {
        ShardLease current = readLease(tx, key);
        if (node == null || node.status() != CrossNodeStatus.UP) {
            return LeaseGrant.rejected(orPlaceholder(key, nodeId), LeaseDirective.FENCE,
                    "节点 " + nodeId + " 未注册或状态不是 UP（Status=" + (node == null ? "未注册" : node.status())
                            + "）：下线中的节点不允许续租");
        }
        Planned planned = planned(tx, key);
        if (planned == null) {
            return LeaseGrant.rejected(orPlaceholder(key, nodeId), LeaseDirective.FENCE,
                    "承载方案里没有 " + key + "：租约只颁给被指派的分片");
        }
        if (!planned.ownerNodeId.equals(nodeId)) {
            // 例外：本节点**已经**持有这一组、且代次不低于方案里的代次 —— 那是控制面交接/接管的结果，
            // 不是「抢」。不让它续租等于把交接做废：新主接手后会在下一次续租被 FENCE 掉，
            // 而承载方案（意图）通常不会随每次切主一起重发。
            // 2026-12-10 交接端到端用例实测踩到：切主成功 → 新主装载 → 下一轮续租被拒 → 立刻 Fence。
            boolean alreadyHolds = current != null && current.ownerNodeId().equals(nodeId)
                    && current.ownerEpoch() >= planned.ownerEpoch;
            if (!alreadyHolds) {
                return LeaseGrant.rejected(orPlaceholder(key, nodeId), LeaseDirective.FENCE,
                        key + " 的承载节点是 " + planned.ownerNodeId + "，不是 " + nodeId
                                + "；改主请走控制面的 switchover / 自动接管");
            }
        }
        long expireAt = nowMs + ttlMs;
        if (current == null) {
            ShardLease created = new ShardLease(key.purpose(), key.snapshotVersion(), key.groupIndex(), nodeId,
                    planned.ownerEpoch, LeaseState.ACTIVE, "", expireAt);
            insert(tx, created, nowMs);
            return LeaseGrant.granted(created);
        }
        if (current.ownerNodeId().equals(nodeId)) {
            if (current.state() == LeaseState.MIGRATING) {
                return LeaseGrant.rejected(current, LeaseDirective.DRAIN,
                        "该组正在交接（目标 " + current.targetNodeId() + "）：请停写 → 刷库 → ReportShardFlushed");
            }
            if (current.state() == LeaseState.RELEASED) {
                ShardLease reactivated = new ShardLease(key.purpose(), key.snapshotVersion(), key.groupIndex(),
                        nodeId, current.ownerEpoch() + 1, LeaseState.ACTIVE, "", expireAt);
                set(tx, reactivated, nowMs);
                return LeaseGrant.granted(reactivated);
            }
            tx.update(SQL_RENEW_LEASE, expireAt, nowMs, key.purpose(), key.snapshotVersion(), key.groupIndex());
            // 必须返回**续期后**的到期时刻：返回值就是调用方「我持有到什么时候」的唯一依据，
            // 回一个旧值会让它对同一个组的到期判断永远停在第一次续租那一刻。
            return LeaseGrant.granted(new ShardLease(current.purpose(), current.snapshotVersion(),
                    current.groupIndex(), nodeId, current.ownerEpoch(), current.state(), current.targetNodeId(),
                    expireAt));
        }
        boolean expired = current.leaseExpireAtMs() <= nowMs;
        if (expired) {
            long epoch = Math.max(current.ownerEpoch() + 1, planned.ownerEpoch);
            ShardLease taken = new ShardLease(key.purpose(), key.snapshotVersion(), key.groupIndex(), nodeId, epoch,
                    LeaseState.ACTIVE, "", expireAt);
            set(tx, taken, nowMs);
            return LeaseGrant.granted(taken);
        }
        return LeaseGrant.rejected(current, LeaseDirective.FENCE,
                "该组仍由 " + current.ownerNodeId() + " 持有（代次 " + current.ownerEpoch() + "，到期 "
                        + current.leaseExpireAtMs() + "）：不要写它");
    }

    // ------------------------------------------------------------------ 交接

    @Override
    public boolean markMigrating(ShardKey key, long expectedEpoch, String targetNodeId, long nowMs) {
        return jdbc.inTransaction(tx -> {
            ShardLease current = readLease(tx, key);
            if (current == null || current.ownerEpoch() != expectedEpoch
                    || current.state() != LeaseState.ACTIVE) {
                return false;
            }
            ShardLease migrating = new ShardLease(current.purpose(), current.snapshotVersion(),
                    current.groupIndex(), current.ownerNodeId(), current.ownerEpoch(), LeaseState.MIGRATING,
                    targetNodeId, current.leaseExpireAtMs());
            set(tx, migrating, nowMs);
            return true;
        });
    }

    @Override
    public Optional<ShardLease> completeHandoff(ShardKey key, long expectedEpoch, long nowMs, long leaseTtlMs,
                                                String stateDigest) {
        return jdbc.inTransaction(tx -> {
            ShardLease current = readLease(tx, key);
            if (current == null || current.state() != LeaseState.MIGRATING
                    || current.ownerEpoch() != expectedEpoch || current.targetNodeId().isBlank()) {
                return Optional.<ShardLease>empty();
            }
            // PreviousNodeId 记下原主：对账不通过时要靠它回退。
            tx.update(SQL_SET_PREVIOUS_NODE, current.ownerNodeId(), nowMs,
                    key.purpose(), key.snapshotVersion(), key.groupIndex());
            ShardLease switched = new ShardLease(current.purpose(), current.snapshotVersion(), current.groupIndex(),
                    current.targetNodeId(), current.ownerEpoch() + 1, LeaseState.ACTIVE, "",
                    nowMs + leaseTtlMs, stateDigest == null ? "" : stateDigest);
            set(tx, switched, nowMs);
            return Optional.of(switched);
        });
    }

    @Override
    public Optional<ShardLease> revertHandoff(ShardKey key, long expectedEpoch, long nowMs, long leaseTtlMs) {
        return jdbc.inTransaction(tx -> {
            ShardLease current = readLease(tx, key);
            if (current == null || current.ownerEpoch() != expectedEpoch) {
                return Optional.<ShardLease>empty();
            }
            String previous = previousNodeOf(tx, key);
            if (previous == null || previous.isBlank()) {
                return Optional.<ShardLease>empty();
            }
            ShardLease reverted = new ShardLease(current.purpose(), current.snapshotVersion(),
                    current.groupIndex(), previous, current.ownerEpoch() + 1, LeaseState.ACTIVE, "",
                    nowMs + leaseTtlMs, "");
            set(tx, reverted, nowMs);
            tx.update(SQL_CLEAR_PREVIOUS_NODE, nowMs, key.purpose(), key.snapshotVersion(), key.groupIndex());
            return Optional.of(reverted);
        });
    }

    @Override
    public Optional<ShardLease> reassign(ShardKey key, long expectedEpoch, String newOwnerNodeId, long nowMs,
                                         long leaseTtlMs, boolean force) {
        return jdbc.inTransaction(tx -> {
            ShardLease current = readLease(tx, key);
            if (current == null || current.ownerEpoch() != expectedEpoch) {
                return Optional.<ShardLease>empty();
            }
            boolean switchable = force || current.state() == LeaseState.MIGRATING
                    || current.leaseExpireAtMs() <= nowMs;
            if (!switchable) {
                return Optional.<ShardLease>empty();
            }
            ShardLease switched = new ShardLease(current.purpose(), current.snapshotVersion(), current.groupIndex(),
                    newOwnerNodeId, current.ownerEpoch() + 1, LeaseState.ACTIVE, "", nowMs + leaseTtlMs);
            set(tx, switched, nowMs);
            return Optional.of(switched);
        });
    }

    // ------------------------------------------------------------------ 读

    @Override
    public List<ShardLease> expiredActive(long nowMs, long graceMs, int limit) {
        return jdbc.query(SQL_EXPIRED, JdbcShardLeaseStore::mapLease, nowMs - graceMs, Math.max(1, limit));
    }

    @Override
    public List<ShardLease> leasesOf(String nodeId) {
        Objects.requireNonNull(nodeId, "nodeId");
        return jdbc.query(SQL_OF_NODE, JdbcShardLeaseStore::mapLease, nodeId);
    }

    // ------------------------------------------------------------------ 与方案对齐

    @Override
    public void alignWithPlacement(String purpose, long snapshotVersion, List<GroupPlacement> placements,
                                   long nowMs, long leaseTtlMs) {
        Objects.requireNonNull(placements, "placements");
        jdbc.inTransaction(tx -> {
            for (GroupPlacement placement : placements) {
                ShardKey key = new ShardKey(purpose, snapshotVersion, placement.groupIndex());
                ShardLease current = readLease(tx, key);
                if (current == null) {
                    insert(tx, new ShardLease(purpose, snapshotVersion, placement.groupIndex(),
                            placement.ownerNodeId(), placement.ownerEpoch(), LeaseState.ACTIVE, "",
                            nowMs + leaseTtlMs), nowMs);
                    continue;
                }
                // 只升不降：方案代次低于库里（例如用旧方案重发）时保留库里的值；
                // 正在交接中的组不碰（否则会把 MIGRATING 打成 ACTIVE，交接就中断了）。
                if (current.state() != LeaseState.ACTIVE || current.ownerEpoch() >= placement.ownerEpoch()) {
                    continue;
                }
                set(tx, new ShardLease(purpose, snapshotVersion, placement.groupIndex(), placement.ownerNodeId(),
                        placement.ownerEpoch(), LeaseState.ACTIVE, "", nowMs + leaseTtlMs), nowMs);
            }
            return null;
        });
    }

    // ------------------------------------------------------------------ 内部

    private ShardLease readLease(Tx tx, ShardKey key) {
        return tx.queryOne(SQL_LEASE_FOR_UPDATE, JdbcShardLeaseStore::mapLease,
                key.purpose(), key.snapshotVersion(), key.groupIndex()).orElse(null);
    }

    private CrossNodeInfo loadNode(Tx tx, String nodeId) {
        return tx.queryOne(SQL_NODE, rs -> new CrossNodeInfo(
                rs.getString(1),
                CrossNodeRole.valueOf(rs.getString(2).trim()),
                CrossNodeStatus.valueOf(rs.getString(3).trim()),
                csvSet(rs.getString(4)),
                csvSet(rs.getString(5)),
                rs.getInt(6), rs.getString(7), rs.getInt(8), rs.getLong(9)), nodeId).orElse(null);
    }

    private Planned planned(Tx tx, ShardKey key) {
        return tx.queryOne(SQL_PLANNED, rs -> new Planned(rs.getString(1), rs.getLong(2)),
                key.purpose(), key.snapshotVersion(), key.groupIndex()).orElse(null);
    }

    private String previousNodeOf(Tx tx, ShardKey key) {
        return tx.queryOne(SQL_PREVIOUS_NODE, rs -> rs.getString(1),
                key.purpose(), key.snapshotVersion(), key.groupIndex()).orElse(null);
    }

    private static ShardLease orPlaceholder(ShardKey key, String nodeId) {
        return new ShardLease(key.purpose(), key.snapshotVersion(), key.groupIndex(), nodeId, 1,
                LeaseState.RELEASED, "", 0L);
    }

    private static void insert(Tx tx, ShardLease lease, long nowMs) {
        tx.update(SQL_INSERT_LEASE, lease.purpose(), lease.snapshotVersion(), lease.groupIndex(),
                lease.ownerNodeId(), lease.ownerEpoch(), lease.state().name(), lease.targetNodeId(),
                lease.leaseExpireAtMs(), lease.stateDigest(), nowMs);
    }

    private static void set(Tx tx, ShardLease lease, long nowMs) {
        tx.update(SQL_SET_LEASE, lease.ownerNodeId(), lease.ownerEpoch(), lease.state().name(),
                lease.targetNodeId(), lease.leaseExpireAtMs(), lease.stateDigest(), nowMs,
                lease.purpose(), lease.snapshotVersion(), lease.groupIndex());
    }

    private static java.util.Set<String> csvSet(String raw) {
        java.util.Set<String> values = new java.util.LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return java.util.Set.of();
        }
        for (String token : raw.split(",")) {
            String value = token.trim();
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        return java.util.Set.copyOf(values);
    }

    private static ShardLease mapLease(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new ShardLease(rs.getString(1), rs.getLong(2), rs.getInt(3), rs.getString(4), rs.getLong(5),
                LeaseState.valueOf(rs.getString(6).trim()), rs.getString(7) == null ? "" : rs.getString(7),
                rs.getLong(8), rs.getString(9) == null ? "" : rs.getString(9));
    }

    private record Planned(String ownerNodeId, long ownerEpoch) {
    }
}
