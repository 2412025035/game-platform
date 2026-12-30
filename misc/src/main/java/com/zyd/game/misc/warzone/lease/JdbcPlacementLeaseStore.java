package com.zyd.game.misc.warzone.lease;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.LongSupplier;

import javax.sql.DataSource;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.JdbcTransactionRunner;
import com.zyd.game.jdbc.RowMapper;
import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.jdbc.SqlTransactionRunner;

/**
 * {@link PlacementLeaseStore} 的 JDBC 实现（控制面服务与 ops-toolkit CLI 共用）。
 *
 * <p>表结构见 {@code 06-resource.schema.sql}：{@code game_unit_lease}（租约/代次/状态）与
 * {@code control_plane_unit_route}（版本化路由快照）。每次控制面写都在<b>同一事务</b>内完成：
 * <ol>
 *   <li>租约按 {@code WHERE OwnerEpoch = expectedEpoch} 条件更新，影响 0 行时回读当前行区分
 *       {@code NOT_FOUND / EPOCH_CONFLICT / STATE_CONFLICT}；</li>
 *   <li>路由行推进 {@code RouteVersion+1} 并写入目标进程组与门槛；目标 {@code PeerHostPort}
 *       从 {@code nodeconfig} 读取；</li>
 *   <li>路由行缺失或 {@code nodeconfig} 缺 peer 时抛异常，整事务回滚（不出现「归属已切、路由未切」）。</li>
 * </ol>
 */
public final class JdbcPlacementLeaseStore implements PlacementLeaseStore {

    static final String SELECT_ONE =
            "SELECT ZoneUnitId,OwnerNodeId,OwnerEpoch,State,LeaseExpireAtMs,UpdatedAtMs"
                    + " FROM `game_unit_lease` WHERE ZoneUnitId=?";

    static final String SELECT_ALL =
            "SELECT ZoneUnitId,OwnerNodeId,OwnerEpoch,State,LeaseExpireAtMs,UpdatedAtMs"
                    + " FROM `game_unit_lease` ORDER BY ZoneUnitId";

    static final String MARK_DRAINING =
            "UPDATE `game_unit_lease` SET State='DRAINING', UpdatedAtMs=?"
                    + " WHERE ZoneUnitId=? AND OwnerEpoch=? AND State='ACTIVE'";

    static final String COMPLETE_HANDOFF =
            "UPDATE `game_unit_lease` SET OwnerNodeId=?, OwnerEpoch=OwnerEpoch+1, State='ACTIVE',"
                    + " LeaseExpireAtMs=0, UpdatedAtMs=?"
                    + " WHERE ZoneUnitId=? AND OwnerEpoch=? AND State='FLUSHED'";

    static final String FORCE_HANDOFF =
            "UPDATE `game_unit_lease` SET OwnerNodeId=?, OwnerEpoch=OwnerEpoch+1, State='ACTIVE',"
                    + " LeaseExpireAtMs=0, UpdatedAtMs=?"
                    + " WHERE ZoneUnitId=? AND OwnerEpoch=?";

    static final String INSERT_STATIC =
            "INSERT INTO `game_unit_lease` (ZoneUnitId,OwnerNodeId,OwnerEpoch,State,LeaseExpireAtMs,UpdatedAtMs)"
                    + " VALUES (?,?,1,'ACTIVE',0,?) ON DUPLICATE KEY UPDATE ZoneUnitId=ZoneUnitId";

    static final String SELECT_NODE_PEER =
            "SELECT PeerHostPort FROM `nodeconfig` WHERE NodeId=?";

    static final String BUMP_ROUTE_VERSION =
            "UPDATE `control_plane_unit_route` SET RouteVersion=RouteVersion+1, UpdatedAtMs=?"
                    + " WHERE ZoneUnitId=?";

    static final String UPDATE_ROUTE =
            "UPDATE `control_plane_unit_route` SET ReleaseGroup=?, PeerHostPort=?, MinClientAsset=?,"
                    + " MinClientVersion=?, RouteVersion=RouteVersion+1, UpdatedAtMs=?"
                    + " WHERE ZoneUnitId=?";

    static final String INSERT_ROUTE =
            "INSERT INTO `control_plane_unit_route` (ZoneUnitId,ReleaseGroup,PeerHostPort,MinClientAsset,"
                    + "MinClientVersion,Held,RouteVersion,TtlMs,UpdatedAtMs) VALUES (?,?,?,?,?,0,1,?,?)"
                    + " ON DUPLICATE KEY UPDATE ZoneUnitId=ZoneUnitId";

    /** 控制面路由快照的默认有效期：180 秒（登录网关刷新周期 60 秒的 3 倍）。 */
    public static final long DEFAULT_ROUTE_TTL_MS = 180_000L;

    private final SqlTransactionRunner db;

    private final LongSupplier clockMs;

    private final PlacementAuditLog auditLog;

    private final String source;

    private final long routeTtlMs;

    public JdbcPlacementLeaseStore(SqlTransactionRunner db, LongSupplier clockMs,
                                   PlacementAuditLog auditLog) {
        this(db, clockMs, auditLog, "control-plane", DEFAULT_ROUTE_TTL_MS);
    }

    public JdbcPlacementLeaseStore(SqlTransactionRunner db, LongSupplier clockMs,
                                   PlacementAuditLog auditLog, String source, long routeTtlMs) {
        this.db = Objects.requireNonNull(db, "db");
        this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
        this.auditLog = Objects.requireNonNull(auditLog, "auditLog");
        this.source = source == null || source.isBlank() ? "control-plane" : source.trim();
        if (routeTtlMs <= 0) {
            throw new IllegalArgumentException("routeTtlMs 必须为正：" + routeTtlMs);
        }
        this.routeTtlMs = routeTtlMs;
    }

    /** 生产构造：{@code Jdbc} 即 {@link SqlTransactionRunner} 的底层读写入口。 */
    public JdbcPlacementLeaseStore(DataSource dataSource, LongSupplier clockMs, PlacementAuditLog auditLog,
                                   String source, long routeTtlMs) {
        this(new JdbcTransactionRunner(new Jdbc(dataSource)), clockMs, auditLog, source, routeTtlMs);
    }

    private static RowMapper<UnitLease> leaseMapper() {
        return rs -> new UnitLease(
                rs.getInt("ZoneUnitId"),
                rs.getInt("OwnerNodeId"),
                rs.getLong("OwnerEpoch"),
                UnitLeaseState.parse(rs.getString("State")),
                rs.getLong("LeaseExpireAtMs"),
                rs.getLong("UpdatedAtMs"));
    }

    @Override
    public Optional<UnitLease> find(int unitId) {
        requireUnit(unitId);
        return db.queryOne(SELECT_ONE, leaseMapper(), Integer.valueOf(unitId));
    }

    @Override
    public List<UnitLease> listAll() {
        return db.query(SELECT_ALL, leaseMapper());
    }

    @Override
    public UnitLease beginDrain(int unitId, long expectedEpoch, String operator, String reason) {
        requireUnit(unitId);
        requireOperatorAndReason(operator, reason);
        long now = clockMs.getAsLong();
        Outcome outcome = db.inTransaction(tx -> {
            UnitLease current = findIn(tx, unitId).orElseThrow(() -> notFound(unitId, "begin-drain"));
            int updated = tx.update(MARK_DRAINING, Long.valueOf(now), Integer.valueOf(unitId),
                    Long.valueOf(expectedEpoch));
            if (updated != 1) {
                throw conflictIn(tx, unitId, expectedEpoch, UnitLeaseState.ACTIVE, "begin-drain");
            }
            int routeUpdated = tx.update(BUMP_ROUTE_VERSION, Long.valueOf(now), Integer.valueOf(unitId));
            if (routeUpdated != 1) {
                throw new PlacementLeaseException(PlacementLeaseException.Code.NOT_FOUND,
                        "单元 " + unitId + " 缺少 control_plane_unit_route 行（租约变更已回滚）");
            }
            UnitLease after = findIn(tx, unitId).orElseThrow(() -> notFound(unitId, "begin-drain"));
            return new Outcome(current, after);
        });
        audit("BEGIN_DRAIN", outcome.before(), outcome.after(), operator, reason, now);
        return outcome.after();
    }

    @Override
    public UnitLease completeHandoff(int unitId, int targetOwnerNodeId, long expectedEpoch,
                                     UnitRouteSpec routeSpec, String operator, String reason) {
        return handoff(unitId, targetOwnerNodeId, expectedEpoch, routeSpec, operator, reason,
                COMPLETE_HANDOFF, "COMPLETE_HANDOFF", false);
    }

    @Override
    public UnitLease rollback(int unitId, int targetOwnerNodeId, long expectedEpoch,
                              UnitRouteSpec routeSpec, String operator, String reason) {
        return handoff(unitId, targetOwnerNodeId, expectedEpoch, routeSpec, operator, reason,
                COMPLETE_HANDOFF, "ROLLBACK", false);
    }

    @Override
    public UnitLease forceHandoff(int unitId, int targetOwnerNodeId, long expectedEpoch,
                                  UnitRouteSpec routeSpec, String operator, String reason) {
        return handoff(unitId, targetOwnerNodeId, expectedEpoch, routeSpec, operator, reason,
                FORCE_HANDOFF, "FORCE_HANDOFF", true);
    }

    private UnitLease handoff(int unitId, int targetOwnerNodeId, long expectedEpoch,
                              UnitRouteSpec routeSpec, String operator, String reason,
                              String leaseSql, String action, boolean force) {
        requireUnit(unitId);
        requireTarget(targetOwnerNodeId);
        requireOperatorAndReason(operator, reason);
        if (routeSpec == null) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                    action + "：releaseGroup / minClientAsset 等路由字段必填");
        }
        long now = clockMs.getAsLong();
        Outcome outcome = db.inTransaction(tx -> {
            UnitLease current = findIn(tx, unitId).orElseThrow(() -> notFound(unitId, action));
            int updated = tx.update(leaseSql, Integer.valueOf(targetOwnerNodeId), Long.valueOf(now),
                    Integer.valueOf(unitId), Long.valueOf(expectedEpoch));
            if (updated != 1) {
                throw conflictIn(tx, unitId, expectedEpoch, force ? null : UnitLeaseState.FLUSHED, action);
            }
            String peer = peerOfNode(tx, targetOwnerNodeId, action);
            int routeUpdated = tx.update(UPDATE_ROUTE, routeSpec.releaseGroup(), peer,
                    routeSpec.minClientAsset(), routeSpec.minClientVersion(), Long.valueOf(now),
                    Integer.valueOf(unitId));
            if (routeUpdated != 1) {
                throw new PlacementLeaseException(PlacementLeaseException.Code.NOT_FOUND,
                        action + "：单元 " + unitId + " 缺少 control_plane_unit_route 行（租约变更已回滚）");
            }
            UnitLease after = findIn(tx, unitId).orElseThrow(() -> notFound(unitId, action));
            return new Outcome(current, after);
        });
        audit(action, outcome.before(), outcome.after(), operator, reason, now);
        return outcome.after();
    }

    @Override
    public int importStatic(Map<Integer, Integer> staticOwners, UnitRouteSpec routeSpec,
                            String operator, String reason) {
        requireOperatorAndReason(operator, reason);
        if (routeSpec == null) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                    "import-static：releaseGroup / minClientAsset 等路由字段必填");
        }
        if (staticOwners == null || staticOwners.isEmpty()) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                    "import-static 需要至少一个单元");
        }
        long now = clockMs.getAsLong();
        List<PlacementAuditEntry> entries = db.inTransaction(tx -> {
            List<PlacementAuditEntry> inserted = new ArrayList<>();
            for (Map.Entry<Integer, Integer> entry : new ArrayList<>(staticOwners.entrySet())) {
                int unitId = entry.getKey() == null ? 0 : entry.getKey().intValue();
                int ownerNodeId = entry.getValue() == null ? 0 : entry.getValue().intValue();
                requireUnit(unitId);
                if (ownerNodeId <= 0) {
                    throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                            "import-static unit=" + unitId + " 的静态 NodeId 必须为正（0 表示未分配）");
                }
                if (findIn(tx, unitId).isPresent()) {
                    continue;
                }
                int rows = tx.update(INSERT_STATIC, Integer.valueOf(unitId), Integer.valueOf(ownerNodeId),
                        Long.valueOf(now));
                if (rows <= 0) {
                    continue;
                }
                String peer = peerOfNode(tx, ownerNodeId, "import-static");
                int routeRows = tx.update(INSERT_ROUTE, Integer.valueOf(unitId), routeSpec.releaseGroup(),
                        peer, routeSpec.minClientAsset(), routeSpec.minClientVersion(),
                        Long.valueOf(routeTtlMs), Long.valueOf(now));
                if (routeRows <= 0) {
                    throw new PlacementLeaseException(PlacementLeaseException.Code.NOT_FOUND,
                            "import-static：单元 " + unitId + " 写 control_plane_unit_route 失败（整事务回滚）");
                }
                inserted.add(new PlacementAuditEntry(now, unitId, "IMPORT_STATIC", "NONE", "ACTIVE",
                        0, ownerNodeId, 0L, 1L, operator.trim(), reason.trim(), source));
            }
            return inserted;
        });
        for (PlacementAuditEntry entry : entries) {
            auditLog.append(entry);
        }
        return entries.size();
    }

    private static Optional<UnitLease> findIn(SqlExecutor tx, int unitId) {
        return tx.queryOne(SELECT_ONE, leaseMapper(), Integer.valueOf(unitId));
    }

    private static String peerOfNode(SqlExecutor tx, int nodeId, String action) {
        String peer = tx.queryString(SELECT_NODE_PEER, Integer.valueOf(nodeId)).orElse("").trim();
        if (peer.isEmpty()) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                    action + "：nodeconfig 缺少 NodeId=" + nodeId + " 的 PeerHostPort");
        }
        return peer;
    }

    private static PlacementLeaseException notFound(int unitId, String action) {
        return new PlacementLeaseException(PlacementLeaseException.Code.NOT_FOUND,
                action + "：单元 " + unitId + " 没有租约行（先 import-static 初始化）");
    }

    private PlacementLeaseException conflictIn(SqlExecutor tx, int unitId, long expectedEpoch,
                                               UnitLeaseState expectedState, String action) {
        UnitLease latest = findIn(tx, unitId).orElse(null);
        if (latest == null) {
            return new PlacementLeaseException(PlacementLeaseException.Code.NOT_FOUND,
                    action + "：单元 " + unitId + " 没有租约行");
        }
        if (latest.ownerEpoch() != expectedEpoch) {
            return new PlacementLeaseException(PlacementLeaseException.Code.EPOCH_CONFLICT,
                    action + "：unit=" + unitId + " expectedEpoch=" + expectedEpoch
                            + " actualEpoch=" + latest.ownerEpoch() + " state=" + latest.state());
        }
        return new PlacementLeaseException(PlacementLeaseException.Code.STATE_CONFLICT,
                action + "：unit=" + unitId + " expectedState="
                        + (expectedState == null ? "ANY" : expectedState)
                        + " actualState=" + latest.state() + " epoch=" + latest.ownerEpoch());
    }

    private void audit(String action, UnitLease from, UnitLease to, String operator, String reason, long now) {
        auditLog.append(new PlacementAuditEntry(now, to.unitId(), action, from.state().name(),
                to.state().name(), from.ownerNodeId(), to.ownerNodeId(), from.ownerEpoch(),
                to.ownerEpoch(), operator.trim(), reason.trim(), source));
    }

    private static void requireUnit(int unitId) {
        if (unitId <= 0) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                    "unitId 必须为正：" + unitId);
        }
    }

    private static void requireTarget(int targetOwnerNodeId) {
        if (targetOwnerNodeId <= 0) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                    "targetOwnerNodeId 必须为正：" + targetOwnerNodeId);
        }
    }

    private static void requireOperatorAndReason(String operator, String reason) {
        if (operator == null || operator.isBlank()) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT, "operator 必填");
        }
        if (reason == null || reason.isBlank()) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT, "reason 必填");
        }
    }

    private record Outcome(UnitLease before, UnitLease after) {
    }
}