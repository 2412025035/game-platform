package com.zyd.game.gm.risk;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@code risk_appeal} 的 JDBC 实现。
 *
 * <p><b>处理是条件更新</b>：{@code UPDATE ... WHERE AppealId = ? AND Status = 'PENDING'}，
 * 受影响行数为 0 就是「已被别人处理」—— 由返回值告诉调用方，而不是先查再改。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态，本类无状态。
 */
public final class JdbcRiskAppealStore implements RiskAppealStore {

    private static final String COLUMNS = "AppealId, RiskGroup, EntityType, EntityId, UserId, Content,"
            + " Status, HandleResult, Operator, CreatedAtMs, DecidedAtMs";

    private static final String SQL_INSERT = "INSERT INTO risk_appeal"
            + "(RiskGroup, EntityType, EntityId, UserId, Content, Status, CreatedAtMs)"
            + " VALUES(?, ?, ?, ?, ?, 'PENDING', ?)";

    private final Jdbc jdbc;

    public JdbcRiskAppealStore(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能为 null（连接池由组合根建，本类不建池）");
        }
        this.jdbc = jdbc;
    }

    @Override
    public RiskAppeal insert(RiskAppeal.NewAppeal appeal) {
        if (appeal == null) {
            throw new IllegalArgumentException("appeal 不能为 null");
        }
        long id = jdbc.insertAndReturnId(SQL_INSERT, appeal.group().name(), appeal.entityType().code(),
                appeal.entityId(), appeal.userId(), appeal.content(), appeal.createdAtMs());
        if (id <= 0) {
            throw new IllegalStateException("risk_appeal 插入后没有拿到自增 id");
        }
        return find(id).orElseThrow(() -> new IllegalStateException("刚写入的申诉 " + id + " 读不到"));
    }

    @Override
    public Optional<RiskAppeal> find(long appealId) {
        if (appealId <= 0) {
            throw new IllegalArgumentException("appealId 必须为正：" + appealId);
        }
        return jdbc.queryOne("SELECT " + COLUMNS + " FROM risk_appeal WHERE AppealId = ?",
                JdbcRiskAppealStore::map, appealId);
    }

    @Override
    public List<RiskAppeal> query(RiskAppeal.Status status, EntityType entityType, String entityId,
                                  int limit) {
        if (limit <= 0 || limit > 500) {
            throw new IllegalArgumentException("limit 必须在 1..500：" + limit);
        }
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM risk_appeal WHERE 1 = 1");
        java.util.List<Object> args = new java.util.ArrayList<>();
        if (status != null) {
            sql.append(" AND Status = ?");
            args.add(status.name());
        }
        if (entityType != null) {
            sql.append(" AND EntityType = ?");
            args.add(entityType.code());
        }
        if (entityId != null && !entityId.isBlank()) {
            sql.append(" AND EntityId = ?");
            args.add(entityId.trim());
        }
        sql.append(" ORDER BY AppealId DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), JdbcRiskAppealStore::map, args.toArray());
    }

    @Override
    public boolean decide(long appealId, RiskAppeal.Status status, String handleResult,
                          String operator, long decidedAtMs) {
        if (status == null || status.pending()) {
            throw new IllegalArgumentException("处理结果必须是终态：" + status);
        }
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("operator 不能为空");
        }
        int rows = jdbc.update("UPDATE risk_appeal SET Status = ?, HandleResult = ?, Operator = ?,"
                        + " DecidedAtMs = ? WHERE AppealId = ? AND Status = 'PENDING'",
                status.name(), handleResult, operator, decidedAtMs, appealId);
        return rows > 0;
    }

    @Override
    public long countPending() {
        return jdbc.queryLong("SELECT COUNT(*) FROM risk_appeal WHERE Status = 'PENDING'").orElse(0L);
    }

    @Override
    public Counts countsSince(long sinceMs) {
        long queued = jdbc.queryLong("SELECT COUNT(*) FROM risk_appeal WHERE CreatedAtMs >= ?", sinceMs)
                .orElse(0L);
        long decided = jdbc.queryLong("SELECT COUNT(*) FROM risk_appeal"
                + " WHERE DecidedAtMs IS NOT NULL AND DecidedAtMs >= ?", sinceMs).orElse(0L);
        java.util.Map<String, Long> byStatus = new java.util.LinkedHashMap<>();
        for (RiskAppeal.Status status : RiskAppeal.Status.values()) {
            if (status.pending()) {
                continue;
            }
            byStatus.put(status.name(), jdbc.queryLong("SELECT COUNT(*) FROM risk_appeal"
                    + " WHERE Status = ? AND DecidedAtMs >= ?", status.name(), sinceMs).orElse(0L));
        }
        java.util.Map<String, java.util.Map<String, Long>> byGroup = new java.util.LinkedHashMap<>();
        for (Object[] row : jdbc.query("SELECT RiskGroup, Status, COUNT(*) AS n FROM risk_appeal"
                        + " WHERE CreatedAtMs >= ? GROUP BY RiskGroup, Status ORDER BY RiskGroup, Status",
                rs -> new Object[] { rs.getString(1), rs.getString(2), rs.getLong(3) }, sinceMs)) {
            byGroup.computeIfAbsent((String) row[0], k -> new java.util.LinkedHashMap<>())
                    .put((String) row[1], (Long) row[2]);
        }
        return new Counts(queued, decided, countPending(), byStatus, byGroup);
    }

    private static RiskAppeal map(ResultSet rs) throws SQLException {
        long userId = rs.getLong("UserId");
        Long user = rs.wasNull() ? null : userId;
        long decided = rs.getLong("DecidedAtMs");
        Long decidedAtMs = rs.wasNull() ? null : decided;
        return new RiskAppeal(
                rs.getLong("AppealId"),
                EntityType.fromCode(rs.getString("EntityType")),
                rs.getString("EntityId"),
                user,
                rs.getString("Content"),
                RiskAppeal.Status.valueOf(rs.getString("Status")),
                rs.getString("HandleResult"),
                rs.getString("Operator"),
                rs.getLong("CreatedAtMs"),
                decidedAtMs,
                RiskGroup.of(rs.getString("RiskGroup")));
    }
}
