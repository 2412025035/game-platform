package com.zyd.game.gm.risk;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@code risk_action} 的 JDBC 实现：<b>只增不改</b>（没有 UPDATE / DELETE）。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态，本类无状态。
 */
public final class JdbcRiskActionStore implements RiskActionStore {

    private static final String COLUMNS = "ActionId, RiskGroup, EntityType, EntityId, Action, Reason,"
            + " Evidence, Operator, ExpireAtMs, CreatedAtMs";

    private static final String SQL_INSERT = "INSERT INTO risk_action"
            + "(RiskGroup, EntityType, EntityId, Action, Reason, Evidence, Operator, ExpireAtMs, CreatedAtMs)"
            + " VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final Jdbc jdbc;

    public JdbcRiskActionStore(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能为 null（连接池由组合根建，本类不建池）");
        }
        this.jdbc = jdbc;
    }

    @Override
    public RiskActionRecord append(RiskActionRecord.NewAction action) {
        if (action == null) {
            throw new IllegalArgumentException("action 不能为 null");
        }
        long id = jdbc.insertAndReturnId(SQL_INSERT, action.group().name(), action.entityType().code(),
                action.entityId(), action.action().name(), action.reason(), action.evidence(),
                action.operator(), action.expireAtMs(), action.createdAtMs());
        if (id <= 0) {
            throw new IllegalStateException("risk_action 插入后没有拿到自增 id");
        }
        return new RiskActionRecord(id, action.entityType(), action.entityId(), action.action(),
                action.reason(), action.evidence(), action.operator(), action.expireAtMs(),
                action.createdAtMs(), action.group());
    }

    @Override
    public List<RiskActionRecord> findByEntity(EntityType entityType, String entityId, int limit) {
        if (limit <= 0 || limit > 500) {
            throw new IllegalArgumentException("limit 必须在 1..500：" + limit);
        }
        String id = entityType.normalizeId(entityId);
        return jdbc.query("SELECT " + COLUMNS + " FROM risk_action WHERE EntityType = ? AND EntityId = ?"
                + " ORDER BY ActionId DESC LIMIT ?", JdbcRiskActionStore::map, entityType.code(), id, limit);
    }

    @Override
    public List<RiskActionRecord> recent(int limit) {
        if (limit <= 0 || limit > 500) {
            throw new IllegalArgumentException("limit 必须在 1..500：" + limit);
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM risk_action ORDER BY ActionId DESC LIMIT ?",
                JdbcRiskActionStore::map, limit);
    }

    @Override
    public java.util.Map<String, Long> countsByActionSince(long sinceMs) {
        return jdbc.query("SELECT Action, COUNT(*) AS n FROM risk_action WHERE CreatedAtMs >= ?"
                        + " GROUP BY Action ORDER BY Action",
                rs -> java.util.Map.entry(rs.getString("Action"), rs.getLong("n")), sinceMs)
                .stream()
                .collect(java.util.stream.Collectors.toMap(java.util.Map.Entry::getKey,
                        java.util.Map.Entry::getValue, (a, b) -> a, java.util.LinkedHashMap::new));
    }

    @Override
    public java.util.Map<String, java.util.Map<String, Long>> countsByGroupAndActionSince(long sinceMs) {
        java.util.Map<String, java.util.Map<String, Long>> result = new java.util.LinkedHashMap<>();
        for (Object[] row : jdbc.query("SELECT RiskGroup, Action, COUNT(*) AS n FROM risk_action"
                        + " WHERE CreatedAtMs >= ? GROUP BY RiskGroup, Action ORDER BY RiskGroup, Action",
                rs -> new Object[] { rs.getString(1), rs.getString(2), rs.getLong(3) }, sinceMs)) {
            result.computeIfAbsent((String) row[0], k -> new java.util.LinkedHashMap<>())
                    .put((String) row[1], (Long) row[2]);
        }
        return result;
    }

    private static RiskActionRecord map(ResultSet rs) throws SQLException {
        long expire = rs.getLong("ExpireAtMs");
        Long expireAtMs = rs.wasNull() ? null : expire;
        return new RiskActionRecord(
                rs.getLong("ActionId"),
                EntityType.fromCode(rs.getString("EntityType")),
                rs.getString("EntityId"),
                RiskActionType.valueOf(rs.getString("Action")),
                rs.getString("Reason"),
                rs.getString("Evidence"),
                rs.getString("Operator"),
                expireAtMs,
                rs.getLong("CreatedAtMs"),
                RiskGroup.of(rs.getString("RiskGroup")));
    }
}
