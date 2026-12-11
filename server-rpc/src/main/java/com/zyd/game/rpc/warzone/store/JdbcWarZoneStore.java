package com.zyd.game.rpc.warzone.store;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.RowMapper;
import com.zyd.game.jdbc.Tx;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.WarZoneDiff;
import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZoneQuery;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.ZoneAssignment;
import com.zyd.game.misc.warzone.publish.EffectiveWindows;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.WarZoneRepository;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.LongSupplier;

/**
 * 用 JDBC 实现的 {@link WarZoneRepository} + {@link WarZoneQuery}（表结构见 {@code game-platform/db/schema/}）。
 *
 * <p><b>本类只写 SQL 与业务判定</b>：取连接、绑参数、映射结果、提交/回滚、异常翻译都在
 * {@code com.zyd.game.jdbc}（自有的薄封装）。这样「真正的判定」一眼可见 ——
 * 这个文件里值得读的就是 {@code append} 里的三步：分配版本、先判幂等、再判乐观锁。
 *
 * <p><b>为什么 {@code append} 要一个「定位行」</b>：{@code SELECT MAX(...) ... FOR UPDATE} 在还没有任何行时
 * 锁不到东西，两个并发发布都会读到「没有」并各自分配版本 1。{@code warzone_revision} 每个用途恰好一行，
 * 先 upsert 再 {@code SELECT ... FOR UPDATE}，才能把「分配版本 + 写记录」真正串起来。
 *
 * <p><b>为什么定位行用 upsert 而不是 {@code INSERT IGNORE}</b>：后者先对已存在的行加共享锁（唯一键检查），
 * 随后 {@code FOR UPDATE} 要把同一行升级成排他锁 —— 两个并发发布会互相等，MySQL 报
 * {@code ERROR 1213 Deadlock}（2026-11-03 实测，4 线程必现）。upsert 一步拿到排他锁。
 *
 * <p><b>读不用事务</b>：版本一旦写入就不可变，且父行与成员行是在<b>同一个事务</b>里提交的，
 * 所以非事务读看到的永远是「已提交的完整版本」（父行可见时成员行必然也可见）；
 * 按 {@code (Purpose, SnapshotVersion)} 读成员也不会串到别的版本。
 * 这里刻意不开事务：发布角色虽然不在游戏服里，但读的次数远多于写，
 * 每次读多两个往返（BEGIN/COMMIT）没有换来任何一致性收益。
 *
 * <p><b>并发</b>：本类无状态，可多线程共享；串行化在数据库侧（行锁 + 事务），不依赖 JVM 锁。
 */
public final class JdbcWarZoneStore implements WarZoneRepository, WarZoneQuery {

    private static final String PUBLICATION_COLUMNS = "Purpose, PeriodKey, SnapshotVersion, DirectoryVersion, "
            + "RuleVersion, EffectiveFromMs, EffectiveToMs, Digest";

    /** 定位行：一次拿到排他锁（见类注释里为什么不是 INSERT IGNORE）。 */
    private static final String SQL_ENSURE_REVISION =
            "INSERT INTO warzone_revision(Purpose, Revision, SnapshotVersion, UpdatedAtMs) VALUES(?, 0, 0, ?) "
                    + "ON DUPLICATE KEY UPDATE UpdatedAtMs = UpdatedAtMs";

    private static final String SQL_LOCK_REVISION =
            "SELECT Revision, SnapshotVersion FROM warzone_revision WHERE Purpose = ? FOR UPDATE";

    private static final String SQL_LATEST_ROW =
            "SELECT Revision, " + PUBLICATION_COLUMNS + " FROM warzone_publication "
                    + "WHERE Purpose = ? ORDER BY Revision DESC LIMIT 1";

    private static final String SQL_CLOSE_PREVIOUS =
            "UPDATE warzone_publication SET EffectiveToMs = ? WHERE Purpose = ? AND Revision = ?";

    private static final String SQL_INSERT_PUBLICATION =
            "INSERT INTO warzone_publication(Purpose, Revision, SnapshotVersion, PeriodKey, Digest, DirectoryVersion, "
                    + "RuleVersion, EffectiveFromMs, EffectiveToMs, Operator, DiffSummary, PublishedAtMs, Forced) "
                    + "VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SQL_INSERT_ZONE =
            "INSERT INTO warzone_publication_zone(Purpose, SnapshotVersion, GroupIndex, ZoneId) VALUES(?, ?, ?, ?)";

    private static final String SQL_INSERT_RESOURCE =
            "INSERT INTO warzone_publication_resource(Purpose, SnapshotVersion, GroupIndex, ResourceId) "
                    + "VALUES(?, ?, ?, ?)";

    private static final String SQL_UPDATE_REVISION =
            "UPDATE warzone_revision SET Revision = ?, SnapshotVersion = ?, UpdatedAtMs = ? WHERE Purpose = ?";

    private static final String SQL_LATEST =
            "SELECT " + PUBLICATION_COLUMNS + " FROM warzone_publication "
                    + "WHERE Purpose = ? ORDER BY SnapshotVersion DESC LIMIT 1";

    private static final String SQL_BY_VERSION =
            "SELECT " + PUBLICATION_COLUMNS + " FROM warzone_publication WHERE Purpose = ? AND SnapshotVersion = ?";

    private static final String SQL_HISTORY =
            "SELECT " + PUBLICATION_COLUMNS + " FROM warzone_publication "
                    + "WHERE Purpose = ? AND EffectiveFromMs < ? AND (EffectiveToMs = -1 OR EffectiveToMs > ?) "
                    + "ORDER BY SnapshotVersion";

    private static final String SQL_EFFECTIVE_AT =
            "SELECT " + PUBLICATION_COLUMNS + " FROM warzone_publication "
                    + "WHERE Purpose = ? AND EffectiveFromMs <= ? AND (EffectiveToMs = -1 OR EffectiveToMs > ?) "
                    + "ORDER BY SnapshotVersion DESC LIMIT 1";

    private static final String SQL_CURRENT_REVISION =
            "SELECT Revision FROM warzone_revision WHERE Purpose = ?";

    private static final String SQL_ZONES =
            "SELECT GroupIndex, ZoneId FROM warzone_publication_zone "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? ORDER BY GroupIndex, ZoneId";

    private static final String SQL_RESOURCES =
            "SELECT GroupIndex, ResourceId FROM warzone_publication_resource "
                    + "WHERE Purpose = ? AND SnapshotVersion = ? ORDER BY GroupIndex, ResourceId";

    private static final RowMapper<SnapshotRow> ROW = rs -> new SnapshotRow(rs.getString(1), rs.getString(2),
            rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getString(8), 0L);

    /** 与 {@link #SQL_LATEST_ROW} 的列序一致：{@code Revision} 在最前。 */
    private static final RowMapper<SnapshotRow> ROW_WITH_REVISION = rs -> new SnapshotRow(rs.getString(2),
            rs.getString(3), rs.getLong(4), rs.getLong(5), rs.getLong(6), rs.getLong(7), rs.getLong(8),
            rs.getString(9), rs.getLong(1));

    private final Jdbc jdbc;
    private final LongSupplier clockMs;

    public JdbcWarZoneStore(DataSource dataSource) {
        this(dataSource, System::currentTimeMillis);
    }

    /**
     * @param clockMs 写 {@code PublishedAtMs} 用的时钟；用例注入固定值，避免「同一秒内两次发布」这类不可复现差异
     */
    public JdbcWarZoneStore(DataSource dataSource, LongSupplier clockMs) {
        this.jdbc = new Jdbc(Objects.requireNonNull(dataSource, "dataSource"));
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    // ------------------------------------------------------------------ 写

    @Override
    public PublishResult append(String purpose, PartitionPlan plan, long effectiveFromMs, long effectiveToMs,
                                long expectedRevision, String operator, PublishMode mode) {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(mode, "mode");
        if (!purpose.equals(plan.purpose())) {
            throw new IllegalArgumentException("purpose 与 plan 不一致：" + purpose + " vs " + plan.purpose());
        }
        return jdbc.inTransaction(tx -> {
            long now = clockMs.getAsLong();
            tx.update(SQL_ENSURE_REVISION, purpose, now);

            RevisionRow revisionRow = tx.queryOne(SQL_LOCK_REVISION,
                            rs -> new RevisionRow(rs.getLong(1), rs.getLong(2)), purpose)
                    .orElseThrow(() -> new IllegalStateException("warzone_revision 定位行不存在：" + purpose));
            SnapshotRow latest = tx.queryOne(SQL_LATEST_ROW, ROW_WITH_REVISION, purpose).orElse(null);

            // 1) 先判幂等：内容完全相同 -> 直接返回已有版本，不写（「响应已提交但响应丢失」的重试靠这条）
            if (latest != null && latest.periodKey.equals(plan.periodKey())
                    && latest.digest.equals(plan.digest())) {
                return PublishResult.idempotent(revisionRow.revision, latest.snapshotVersion);
            }
            // 2) 再判乐观锁
            if (revisionRow.revision != expectedRevision) {
                return PublishResult.conflict(revisionRow.revision,
                        "修订号已变化：期望 " + expectedRevision + "，当前 " + revisionRow.revision);
            }
            // 3) 替换已发布内容（同期重发 / 落在上一版显式区间内）必须显式 FORCE
            if (latest != null && mode != PublishMode.FORCE
                    && PublishMode.replacesPublishedContent(latest.periodKey, latest.effectiveFromMs,
                    latest.effectiveToMs, plan.periodKey(), effectiveFromMs)) {
                throw new IllegalArgumentException("同期重发或在生效期内替换必须显式 FORCE："
                        + "当前版本 v" + latest.snapshotVersion + "（周期 " + latest.periodKey
                        + "，生效 [" + latest.effectiveFromMs + "," + latest.effectiveToMs + ")），"
                        + "新版本周期 " + plan.periodKey() + "，起点 " + effectiveFromMs
                        + "。这会把当前这一期切成两段，确认要改请用 FORCE");
            }

            // 4) 分配版本、衔接上一版、写记录与成员
            long newVersion = revisionRow.lastVersion + 1;
            long newRevision = revisionRow.revision + 1;
            String diffSummary = null;
            if (latest != null) {
                long closedEnd = EffectiveWindows.replacedEnd(latest.effectiveFromMs, effectiveFromMs);
                tx.update(SQL_CLOSE_PREVIOUS, closedEnd, purpose, latest.revision);
                // 差异摘要由实现算（契约里不传）：上一版是已提交的不可变版本，用独立连接读它是安全的。
                diffSummary = WarZoneDiff.between(plan, load(latest)).summary();
            }
            insertPublication(tx, purpose, newRevision, newVersion, plan, effectiveFromMs, effectiveToMs, now,
                    operator, diffSummary, mode == PublishMode.FORCE);
            insertMembers(tx, purpose, newVersion, plan);
            tx.update(SQL_UPDATE_REVISION, newRevision, newVersion, now, purpose);
            return PublishResult.published(newRevision, newVersion);
        });
    }

    private void insertPublication(Tx tx, String purpose, long revision, long version, PartitionPlan plan,
                                   long effectiveFromMs, long effectiveToMs, long now, String operator,
                                   String diffSummary, boolean forced) {
        // operator 原样存（契约要求）：空串表示「不知道」，不编造来源 —— 事后追责会指向一个不存在的人。
        // Forced 留痕：强改会在记录里可查（监控可以直接按这一列捞「哪一期被中途换过」）。
        tx.update(SQL_INSERT_PUBLICATION, purpose, revision, version, plan.periodKey(), plan.digest(),
                plan.directoryVersion(), plan.ruleVersion(), effectiveFromMs, effectiveToMs, operator, diffSummary,
                now, forced ? 1 : 0);
    }

    private void insertMembers(Tx tx, String purpose, long version, PartitionPlan plan) {
        List<Object[]> zones = new ArrayList<>();
        List<Object[]> resources = new ArrayList<>();
        for (ZoneAssignment group : plan.groups()) {
            for (int zoneId : group.zoneIds()) {
                zones.add(new Object[]{purpose, version, group.groupIndex(), zoneId});
            }
            for (int resourceId : group.resourceIds()) {
                resources.add(new Object[]{purpose, version, group.groupIndex(), resourceId});
            }
        }
        tx.batch(SQL_INSERT_ZONE, zones);
        tx.batch(SQL_INSERT_RESOURCE, resources);
    }

    // ------------------------------------------------------------------ 读（WarZoneRepository）

    @Override
    public Optional<WarZoneSnapshot> latest(String purpose) {
        return readOne(SQL_LATEST, purpose);
    }

    @Override
    public Optional<WarZoneSnapshot> snapshot(String purpose, long snapshotVersion) {
        return readOne(SQL_BY_VERSION, purpose, snapshotVersion);
    }

    @Override
    public List<WarZoneSnapshot> history(String purpose, long fromMs, long toMs) {
        List<SnapshotRow> rows = jdbc.query(SQL_HISTORY, ROW, purpose, toMs, fromMs);
        List<WarZoneSnapshot> snapshots = new ArrayList<>(rows.size());
        for (SnapshotRow row : rows) {
            snapshots.add(load(row));
        }
        return List.copyOf(snapshots);
    }

    @Override
    public long currentRevision(String purpose) {
        return jdbc.queryLong(SQL_CURRENT_REVISION, purpose).orElse(0L);
    }

    // ------------------------------------------------------------------ 读（WarZoneQuery）

    @Override
    public WarZoneSnapshot snapshotFor(String purpose, long atMs) {
        return readOne(SQL_EFFECTIVE_AT, purpose, atMs, atMs)
                .orElseThrow(() -> new WarZoneNotPublishedException(purpose, atMs));
    }

    @Override
    public Optional<WarZoneSnapshot> latestFor(String purpose) {
        return latest(purpose);
    }

    @Override
    public Optional<WarZoneSnapshot> versionFor(String purpose, long snapshotVersion) {
        return snapshot(purpose, snapshotVersion);
    }

    @Override
    public WarZoneRef warZoneOf(String purpose, long atMs, int zoneId) {
        return snapshotFor(purpose, atMs).warZoneOf(zoneId);
    }

    // ------------------------------------------------------------------ 内部

    /** 读一份快照（父行 + 成员行；不开事务，理由见类注释）。 */
    private Optional<WarZoneSnapshot> readOne(String sql, Object... args) {
        return jdbc.queryOne(sql, ROW, args).map(this::load);
    }

    private WarZoneSnapshot load(SnapshotRow row) {
        Map<Integer, List<Integer>> zones = readMembers(SQL_ZONES, row);
        Map<Integer, List<Integer>> resources = readMembers(SQL_RESOURCES, row);
        TreeSet<Integer> groups = new TreeSet<>();
        groups.addAll(zones.keySet());
        groups.addAll(resources.keySet());
        List<WarZone> warZones = new ArrayList<>(groups.size());
        for (int groupIndex : groups) {
            warZones.add(new WarZone(
                    new WarZoneRef(row.purpose, row.periodKey, groupIndex),
                    zones.getOrDefault(groupIndex, List.of()),
                    resources.getOrDefault(groupIndex, List.of())));
        }
        return new WarZoneSnapshot(row.purpose, row.periodKey, row.snapshotVersion, row.directoryVersion,
                row.ruleVersion, row.effectiveFromMs, row.effectiveToMs, warZones, row.digest);
    }

    private Map<Integer, List<Integer>> readMembers(String sql, SnapshotRow row) {
        Map<Integer, List<Integer>> collected = new TreeMap<>();
        List<int[]> pairs = jdbc.query(sql, rs -> new int[]{rs.getInt(1), rs.getInt(2)},
                row.purpose, row.snapshotVersion);
        for (int[] pair : pairs) {
            collected.computeIfAbsent(pair[0], key -> new ArrayList<>()).add(pair[1]);
        }
        Map<Integer, List<Integer>> result = new LinkedHashMap<>();
        collected.forEach((group, values) -> result.put(group, List.copyOf(values)));
        return result;
    }

    /** 定位行上的一次读（修订号 + 已分配的最大版本号）。 */
    private record RevisionRow(long revision, long lastVersion) {
    }

    /** 一行已发布记录（不含成员）。{@code revision} 只在「读最新行」时有用。 */
    private record SnapshotRow(String purpose, String periodKey, long snapshotVersion, long directoryVersion,
                               long ruleVersion, long effectiveFromMs, long effectiveToMs, String digest,
                               long revision) {
    }
}
