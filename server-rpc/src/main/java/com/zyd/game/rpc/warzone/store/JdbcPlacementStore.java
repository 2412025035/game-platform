package com.zyd.game.rpc.warzone.store;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

import javax.sql.DataSource;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.Tx;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.PlacementPlan;
import com.zyd.game.misc.warzone.placement.PlacementPublishResult;
import com.zyd.game.misc.warzone.placement.PlacementQuery;
import com.zyd.game.misc.warzone.placement.PlacementRepository;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;

/**
 * 用 JDBC 实现的 {@link PlacementRepository} + {@link PlacementQuery}（表见 {@code db/schema/10-*}）。
 *
 * <p><b>发布为什么用一个 {@code (Purpose, SnapshotVersion)} 的定位行</b>：与 {@code warzone_revision}
 * 完全同一条理由 —— 没有行时 {@code SELECT MAX(...) FOR UPDATE} 锁不到东西，两个并发发布会各发一个版本 1。
 *
 * <p><b>「期内搬组」为什么要先看租约</b>：承载方案可以随时重发（下一期、缩容、切主后对齐），
 * 但如果某个组在<b>旧节点上还活着</b>（租约 ACTIVE 且未过期），直接改归属等于让两台进程同时写它。
 * 所以默认拒绝并提示先走 {@code switchover}；显式 {@code force} 才允许，
 * 而 force 会留在发布记录里（{@code Forced=1}）供事后追责。
 *
 * <p><b>读不用事务</b>：版本一旦写入就不可变，父行与成员行在同一事务里提交；
 * 读的次数远多于写，每次多两个往返换不到一致性收益。
 *
 * <p><b>并发</b>：无状态；串行化在数据库侧（行锁 + 事务）。
 */
public final class JdbcPlacementStore implements PlacementRepository, PlacementQuery {

    private static final String PUB_COLUMNS = "Purpose, SnapshotVersion, PlacementVersion, PolicyVersion, Digest";

    private static final String SQL_ENSURE_REVISION =
            "INSERT INTO cross_placement_revision(Purpose, SnapshotVersion, Revision, PlacementVersion, UpdatedAtMs) "
                    + "VALUES(?, ?, 0, 0, ?) ON DUPLICATE KEY UPDATE UpdatedAtMs = UpdatedAtMs";

    private static final String SQL_LOCK_REVISION =
            "SELECT Revision, PlacementVersion FROM cross_placement_revision "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? FOR UPDATE";

    private static final String SQL_LATEST_PUB =
            "SELECT " + PUB_COLUMNS + " FROM cross_placement_publication "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? ORDER BY PlacementVersion DESC LIMIT 1";

    private static final String SQL_INSERT_PUB =
            "INSERT INTO cross_placement_publication(Purpose, SnapshotVersion, PlacementVersion, PolicyVersion, "
                    + "Digest, Operator, DiffSummary, Forced, PublishedAtMs) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SQL_INSERT_GROUP =
            "INSERT INTO cross_placement_group(Purpose, SnapshotVersion, PlacementVersion, GroupIndex, OwnerNodeId, "
                    + "OwnerEpoch) VALUES(?, ?, ?, ?, ?, ?)";

    private static final String SQL_UPDATE_REVISION =
            "UPDATE cross_placement_revision SET Revision = ?, PlacementVersion = ?, UpdatedAtMs = ? "
                    + "WHERE Purpose = ? AND SnapshotVersion = ?";

    private static final String SQL_LATEST =
            "SELECT " + PUB_COLUMNS + " FROM cross_placement_publication "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? ORDER BY PlacementVersion DESC LIMIT 1";

    private static final String SQL_BY_VERSION =
            "SELECT " + PUB_COLUMNS + " FROM cross_placement_publication "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? AND PlacementVersion = ?";

    private static final String SQL_GROUPS =
            "SELECT GroupIndex, OwnerNodeId, OwnerEpoch FROM cross_placement_group "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? AND PlacementVersion = ? ORDER BY GroupIndex";

    private static final String SQL_CURRENT_REVISION =
            "SELECT Revision FROM cross_placement_revision WHERE Purpose = ? AND SnapshotVersion = ?";

    private static final String SQL_LATEST_SHARD_VERSION =
            "SELECT MAX(SnapshotVersion) FROM warzone_publication WHERE Purpose = ?";

    /** 仍在运行的租约（未过期的 ACTIVE）：搬组前要拿它做守卫。 */
    private static final String SQL_LIVE_LEASES =
            "SELECT GroupIndex, OwnerNodeId FROM cross_shard_lease "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? AND State = 'ACTIVE' AND LeaseExpireAtMs > ?";

    private static final String SQL_LEASES_OF =
            "SELECT Purpose, SnapshotVersion, GroupIndex, OwnerNodeId, OwnerEpoch, State, TargetNodeId, "
                    + "LeaseExpireAtMs FROM cross_shard_lease WHERE OwnerNodeId = ? "
                    + "AND State IN ('ACTIVE', 'MIGRATING') ORDER BY Purpose, SnapshotVersion, GroupIndex";

    private final Jdbc jdbc;

    private final LongSupplier clockMs;

    private final JdbcCrossNodeStore nodeStore;

    private final JdbcShardLeaseStore leaseStore;

    public JdbcPlacementStore(DataSource dataSource) {
        this(dataSource, System::currentTimeMillis);
    }

    public JdbcPlacementStore(DataSource dataSource, LongSupplier clockMs) {
        Objects.requireNonNull(dataSource, "dataSource");
        this.jdbc = new Jdbc(dataSource);
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.nodeStore = new JdbcCrossNodeStore(dataSource);
        this.leaseStore = new JdbcShardLeaseStore(dataSource);
    }

    // ------------------------------------------------------------------ 写

    @Override
    public PlacementPublishResult append(String purpose, PlacementPlan plan, long expectedRevision, String operator,
                                         boolean force) {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(plan, "plan");
        if (!purpose.equals(plan.purpose())) {
            throw new IllegalArgumentException("purpose 与 plan 不一致：" + purpose + " vs " + plan.purpose());
        }
        long snapshotVersion = plan.snapshotVersion();
        return jdbc.inTransaction(tx -> {
            long now = clockMs.getAsLong();
            tx.update(SQL_ENSURE_REVISION, purpose, snapshotVersion, now);
            RevisionRow revisionRow = tx.queryOne(SQL_LOCK_REVISION,
                            rs -> new RevisionRow(rs.getLong(1), rs.getLong(2)), purpose, snapshotVersion)
                    .orElseThrow(() -> new IllegalStateException(
                            "cross_placement_revision 定位行不存在：" + purpose + " v" + snapshotVersion));
            LatestRow latest = tx.queryOne(SQL_LATEST_PUB,
                    rs -> new LatestRow(rs.getLong(3), rs.getLong(4), rs.getString(5)),
                    purpose, snapshotVersion).orElse(null);

            // 1) 幂等：同策略版本 + 同摘要 → 直接返回已有版本（应答丢失后的重试走这条）
            if (latest != null && latest.policyVersion == plan.policyVersion()
                    && latest.digest.equals(plan.digest())) {
                return PlacementPublishResult.idempotent(revisionRow.revision, latest.placementVersion);
            }
            // 2) 乐观锁
            if (revisionRow.revision != expectedRevision) {
                return PlacementPublishResult.conflict(revisionRow.revision,
                        "修订号已变化：期望 " + expectedRevision + "，当前 " + revisionRow.revision);
            }
            // 3) 期内搬组守卫：旧节点上还活着的组，必须先走 switchover（或显式 force）
            if (!force) {
                String blocked = liveLeaseConflict(tx, purpose, snapshotVersion, plan, now);
                if (blocked != null) {
                    return PlacementPublishResult.conflict(revisionRow.revision, blocked);
                }
            }

            long newVersion = revisionRow.placementVersion + 1;
            long newRevision = revisionRow.revision + 1;
            tx.update(SQL_INSERT_PUB, purpose, snapshotVersion, newVersion, plan.policyVersion(), plan.digest(),
                    operator == null ? "" : operator, plan.diff().empty() ? null : plan.diff().summary(),
                    force ? 1 : 0, now);
            List<Object[]> groups = new ArrayList<>(plan.placements().size());
            for (GroupPlacement placement : plan.placements()) {
                groups.add(new Object[]{purpose, snapshotVersion, newVersion, placement.groupIndex(),
                        placement.ownerNodeId(), placement.ownerEpoch()});
            }
            tx.batch(SQL_INSERT_GROUP, groups);
            tx.update(SQL_UPDATE_REVISION, newRevision, newVersion, now, purpose, snapshotVersion);
            return PlacementPublishResult.published(newRevision, newVersion);
        });
    }

    /**
     * 找出「旧节点上仍在运行、但新方案要把它搬走」的组。
     *
     * @return 人可读的拒绝原因；没有冲突返回 {@code null}
     */
    private String liveLeaseConflict(Tx tx, String purpose, long snapshotVersion, PlacementPlan plan, long now) {
        Map<Integer, String> live = new LinkedHashMap<>();
        for (GroupIndexOwner row : tx.query(SQL_LIVE_LEASES,
                rs -> new GroupIndexOwner(rs.getInt(1), rs.getString(2)), purpose, snapshotVersion, now)) {
            live.put(row.groupIndex, row.ownerNodeId);
        }
        List<String> conflicts = new ArrayList<>();
        for (GroupPlacement placement : plan.placements()) {
            String running = live.get(placement.groupIndex());
            if (running != null && !running.equals(placement.ownerNodeId())) {
                conflicts.add("第 " + placement.groupIndex() + " 组仍在 " + running + " 上运行（租约未过期），"
                        + "新方案要改到 " + placement.ownerNodeId());
            }
        }
        if (conflicts.isEmpty()) {
            return null;
        }
        return "拒绝期内搬组：" + String.join("；", conflicts)
                + "。请先对该组发起 switchover（原主刷库后交接），或显式 force 并在发布记录里留痕";
    }

    @Override
    public long currentRevision(String purpose, long snapshotVersion) {
        return jdbc.queryLong(SQL_CURRENT_REVISION, purpose, snapshotVersion).orElse(0L);
    }

    // ------------------------------------------------------------------ 读

    @Override
    public Optional<PlacementSnapshot> latest(String purpose, long snapshotVersion) {
        return readOne(SQL_LATEST, purpose, snapshotVersion);
    }

    @Override
    public Optional<PlacementSnapshot> byVersion(String purpose, long snapshotVersion, long placementVersion) {
        return readOne(SQL_BY_VERSION, purpose, snapshotVersion, placementVersion);
    }

    @Override
    public Optional<Long> latestSnapshotVersion(String purpose) {
        long value = jdbc.queryLong(SQL_LATEST_SHARD_VERSION, purpose).orElse(0L);
        return value > 0 ? Optional.of(value) : Optional.empty();
    }

    @Override
    public com.zyd.game.misc.warzone.placement.NodeDirectory nodeDirectory() {
        return nodeStore.directory();
    }

    @Override
    public List<com.zyd.game.misc.warzone.placement.ShardLease> leasesOf(String nodeId) {
        return leaseStore.leasesOf(nodeId);
    }

    private Optional<PlacementSnapshot> readOne(String sql, Object... args) {
        return jdbc.queryOne(sql, JdbcPlacementStore::mapRow, args).map(this::load);
    }

    private PlacementSnapshot load(PubRow row) {
        List<GroupPlacement> placements = jdbc.query(SQL_GROUPS,
                rs -> new GroupPlacement(rs.getInt(1), rs.getString(2), rs.getLong(3)),
                row.purpose, row.snapshotVersion, row.placementVersion);
        return new PlacementSnapshot(row.purpose, row.snapshotVersion, row.placementVersion, row.policyVersion,
                placements, row.digest);
    }

    private static PubRow mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new PubRow(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getString(5));
    }

    private record RevisionRow(long revision, long placementVersion) {
    }

    private record LatestRow(long placementVersion, long policyVersion, String digest) {
    }

    private record PubRow(String purpose, long snapshotVersion, long placementVersion, long policyVersion,
                          String digest) {
    }

    private record GroupIndexOwner(int groupIndex, String ownerNodeId) {
    }
}
