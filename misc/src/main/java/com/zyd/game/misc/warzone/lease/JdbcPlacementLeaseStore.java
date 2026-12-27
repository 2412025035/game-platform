package com.zyd.game.misc.warzone.lease;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

import javax.sql.DataSource;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * {@link PlacementLeaseStore} 的 JDBC 实现（控制面服务与 ops-toolkit CLI 共用）。
 *
 * <p>表结构复用 {@code 06-resource.schema.sql} 的 {@code game_unit_lease}，M1 零 DDL。
 * 每次写都是条件 UPDATE；影响 0 行时再读当前行，区分 {@code NOT_FOUND} / {@code EPOCH_CONFLICT} /
 * {@code STATE_CONFLICT}。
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

    private final SqlExecutor executor;

    private final LongSupplier clockMs;

    private final PlacementAuditLog auditLog;

    private final String source;

    public JdbcPlacementLeaseStore(SqlExecutor executor, LongSupplier clockMs, PlacementAuditLog auditLog) {
        this(executor, clockMs, auditLog, "control-plane");
    }

    public JdbcPlacementLeaseStore(SqlExecutor executor, LongSupplier clockMs, PlacementAuditLog auditLog,
                                   String source) {
        this.executor = java.util.Objects.requireNonNull(executor, "executor");
        this.clockMs = clockMs == null ? System::currentTimeMillis : clockMs;
        this.auditLog = java.util.Objects.requireNonNull(auditLog, "auditLog");
        this.source = source == null || source.isBlank() ? "control-plane" : source.trim();
    }

    /** 生产构造：{@code Jdbc} 即 {@link SqlExecutor}。 */
    public JdbcPlacementLeaseStore(DataSource dataSource, LongSupplier clockMs, PlacementAuditLog auditLog,
                                   String source) {
        this(new Jdbc(dataSource), clockMs, auditLog, source);
    }

    @Override
    public Optional<UnitLease> find(int unitId) {
        requireUnit(unitId);
        return executor.queryOne(SELECT_ONE, rs -> new UnitLease(
                rs.getInt("ZoneUnitId"),
                rs.getInt("OwnerNodeId"),
                rs.getLong("OwnerEpoch"),
                UnitLeaseState.parse(rs.getString("State")),
                rs.getLong("LeaseExpireAtMs"),
                rs.getLong("UpdatedAtMs")), Integer.valueOf(unitId));
    }

    @Override
    public List<UnitLease> listAll() {
        return executor.query(SELECT_ALL, rs -> new UnitLease(
                rs.getInt("ZoneUnitId"),
                rs.getInt("OwnerNodeId"),
                rs.getLong("OwnerEpoch"),
                UnitLeaseState.parse(rs.getString("State")),
                rs.getLong("LeaseExpireAtMs"),
                rs.getLong("UpdatedAtMs")));
    }

    @Override
    public UnitLease beginDrain(int unitId, long expectedEpoch, String operator, String reason) {
        requireUnit(unitId);
        requireOperatorAndReason(operator, reason);
        UnitLease current = currentOrNotFound(unitId);
        long now = clockMs.getAsLong();
        int updated = executor.update(MARK_DRAINING, Long.valueOf(now), Integer.valueOf(unitId),
                Long.valueOf(expectedEpoch));
        UnitLease after = updated == 1 ? currentOrNotFound(unitId)
                : throwConflict(unitId, expectedEpoch, UnitLeaseState.ACTIVE, "begin-drain");
        audit("BEGIN_DRAIN", current, after, operator, reason, now);
        return after;
    }

    @Override
    public UnitLease completeHandoff(int unitId, int targetOwnerNodeId, long expectedEpoch, String operator,
                                     String reason) {
        return handoff(unitId, targetOwnerNodeId, expectedEpoch, operator, reason, "COMPLETE_HANDOFF");
    }

    @Override
    public UnitLease rollback(int unitId, int targetOwnerNodeId, long expectedEpoch, String operator,
                              String reason) {
        return handoff(unitId, targetOwnerNodeId, expectedEpoch, operator, reason, "ROLLBACK");
    }

    private UnitLease handoff(int unitId, int targetOwnerNodeId, long expectedEpoch, String operator,
                              String reason, String action) {
        requireUnit(unitId);
        requireTarget(targetOwnerNodeId);
        requireOperatorAndReason(operator, reason);
        UnitLease current = currentOrNotFound(unitId);
        long now = clockMs.getAsLong();
        int updated = executor.update(COMPLETE_HANDOFF, Integer.valueOf(targetOwnerNodeId),
                Long.valueOf(now), Integer.valueOf(unitId), Long.valueOf(expectedEpoch));
        UnitLease after = updated == 1 ? currentOrNotFound(unitId)
                : throwConflict(unitId, expectedEpoch, UnitLeaseState.FLUSHED, action);
        audit(action, current, after, operator, reason, now);
        return after;
    }

    @Override
    public UnitLease forceHandoff(int unitId, int targetOwnerNodeId, long expectedEpoch, String operator,
                                  String reason) {
        requireUnit(unitId);
        requireTarget(targetOwnerNodeId);
        requireOperatorAndReason(operator, reason);
        UnitLease current = currentOrNotFound(unitId);
        long now = clockMs.getAsLong();
        int updated = executor.update(FORCE_HANDOFF, Integer.valueOf(targetOwnerNodeId),
                Long.valueOf(now), Integer.valueOf(unitId), Long.valueOf(expectedEpoch));
        UnitLease after;
        if (updated == 1) {
            after = currentOrNotFound(unitId);
        } else {
            UnitLease latest = find(unitId).orElse(null);
            if (latest == null) {
                throw new PlacementLeaseException(PlacementLeaseException.Code.NOT_FOUND,
                        "单元 " + unitId + " 没有租约行");
            }
            throw new PlacementLeaseException(PlacementLeaseException.Code.EPOCH_CONFLICT,
                    "force-handoff unit=" + unitId + " expectedEpoch=" + expectedEpoch
                            + " actualEpoch=" + latest.ownerEpoch() + " state=" + latest.state());
        }
        audit("FORCE_HANDOFF", current, after, operator, reason, now);
        return after;
    }

    @Override
    public int importStatic(Map<Integer, Integer> staticOwners, String operator, String reason) {
        requireOperatorAndReason(operator, reason);
        if (staticOwners == null || staticOwners.isEmpty()) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                    "import-static 需要至少一个单元");
        }
        int inserted = 0;
        for (Map.Entry<Integer, Integer> entry : new ArrayList<>(staticOwners.entrySet())) {
            int unitId = entry.getKey() == null ? 0 : entry.getKey().intValue();
            int ownerNodeId = entry.getValue() == null ? 0 : entry.getValue().intValue();
            requireUnit(unitId);
            if (ownerNodeId <= 0) {
                throw new PlacementLeaseException(PlacementLeaseException.Code.BAD_INPUT,
                        "import-static unit=" + unitId + " 的静态 NodeId 必须为正（0 表示未分配）");
            }
            if (find(unitId).isPresent()) {
                continue;
            }
            long now = clockMs.getAsLong();
            int rows = executor.update(INSERT_STATIC, Integer.valueOf(unitId), Integer.valueOf(ownerNodeId),
                    Long.valueOf(now));
            if (rows > 0) {
                inserted++;
                auditLog.append(new PlacementAuditEntry(now, unitId, "IMPORT_STATIC", "NONE", "ACTIVE",
                        0, ownerNodeId, 0L, 1L, operator, reason, source));
                // 审计失败会抛；此时行已插入，重跑 import-static 幂等（已存在则跳过）。
            }
        }
        return inserted;
    }

    private UnitLease currentOrNotFound(int unitId) {
        return find(unitId).orElseThrow(() -> new PlacementLeaseException(
                PlacementLeaseException.Code.NOT_FOUND,
                "单元 " + unitId + " 没有租约行（先 import-static 初始化）"));
    }

    private UnitLease throwConflict(int unitId, long expectedEpoch, UnitLeaseState expectedState,
                                    String action) {
        UnitLease latest = find(unitId).orElse(null);
        if (latest == null) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.NOT_FOUND,
                    action + "：单元 " + unitId + " 没有租约行");
        }
        if (latest.ownerEpoch() != expectedEpoch) {
            throw new PlacementLeaseException(PlacementLeaseException.Code.EPOCH_CONFLICT,
                    action + "：unit=" + unitId + " expectedEpoch=" + expectedEpoch
                            + " actualEpoch=" + latest.ownerEpoch() + " state=" + latest.state());
        }
        throw new PlacementLeaseException(PlacementLeaseException.Code.STATE_CONFLICT,
                action + "：unit=" + unitId + " expectedState=" + expectedState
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
}
