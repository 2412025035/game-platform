package com.zyd.game.gm.risk;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@code risk_review} 的 JDBC 实现。
 *
 * <p><b>处理是条件更新</b>：{@code UPDATE ... WHERE ReviewId = ? AND Status = 'PENDING'}，
 * 受影响行数为 0 就是「已被别人处理」—— 由返回值告诉调用方，而不是先查再改
 * （先查再改在两个 GM 并发时都会看到 PENDING，然后都处理成功）。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态，本类无状态。
 */
public final class JdbcRiskReviewStore implements RiskReviewStore {

    /** 档位的固定枚举顺序：分布按 L0..L6 输出，便于前端稳定渲染。 */
    private static final java.util.List<String> LEVELS =
            java.util.List.of("L0", "L1", "L2", "L3", "L4", "L5", "L6");

    private static final String COLUMNS = "ReviewId, RiskGroup, EntityType, EntityId, Level, Reason,"
            + " Signals, Status, Source, CreatedAtMs, DecidedAtMs, DecidedBy, Decision";

    private static final String SQL_INSERT = "INSERT INTO risk_review"
            + "(RiskGroup, EntityType, EntityId, Level, Reason, Signals, Status, Source, CreatedAtMs)"
            + " VALUES(?, ?, ?, ?, ?, ?, 'PENDING', ?, ?)";

    private static final String SQL_FIND = "SELECT " + COLUMNS + " FROM risk_review WHERE ReviewId = ?";

    private final Jdbc jdbc;

    public JdbcRiskReviewStore(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能为 null（连接池由组合根建，本类不建池）");
        }
        this.jdbc = jdbc;
    }

    @Override
    public RiskReview insert(RiskReview.NewReview review) {
        if (review == null) {
            throw new IllegalArgumentException("review 不能为 null");
        }
        long id = jdbc.insertAndReturnId(SQL_INSERT, review.group().name(), review.entityType().code(),
                review.entityId(), review.level(), review.reason(), review.signals(),
                review.source(), review.createdAtMs());
        if (id <= 0) {
            throw new IllegalStateException("risk_review 插入后没有拿到自增 id");
        }
        return find(id).orElseThrow(() -> new IllegalStateException("刚写入的线索 " + id + " 读不到"));
    }

    @Override
    public Optional<RiskReview> find(long reviewId) {
        if (reviewId <= 0) {
            throw new IllegalArgumentException("reviewId 必须为正：" + reviewId);
        }
        return jdbc.queryOne(SQL_FIND, JdbcRiskReviewStore::map, reviewId);
    }

    @Override
    public List<RiskReview> query(RiskReview.Status status, EntityType entityType, String entityId,
                                  int limit) {
        if (limit <= 0 || limit > 500) {
            throw new IllegalArgumentException("limit 必须在 1..500：" + limit);
        }
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM risk_review WHERE 1 = 1");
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
        sql.append(" ORDER BY ReviewId DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), JdbcRiskReviewStore::map, args.toArray());
    }

    @Override
    public boolean decide(long reviewId, RiskReview.Status status, String decidedBy, String decision,
                          long decidedAtMs) {
        if (status == null || status.pending()) {
            throw new IllegalArgumentException("处理结果必须是终态：" + status);
        }
        if (decidedBy == null || decidedBy.isBlank()) {
            throw new IllegalArgumentException("decidedBy 不能为空");
        }
        int rows = jdbc.update("UPDATE risk_review SET Status = ?, DecidedAtMs = ?, DecidedBy = ?,"
                        + " Decision = ? WHERE ReviewId = ? AND Status = 'PENDING'",
                status.name(), decidedAtMs, decidedBy, decision, reviewId);
        return rows > 0;
    }

    @Override
    public long countPending() {
        return jdbc.queryLong("SELECT COUNT(*) FROM risk_review WHERE Status = 'PENDING'").orElse(0L);
    }

    @Override
    public Counts countsSince(long sinceMs) {
        long queued = jdbc.queryLong("SELECT COUNT(*) FROM risk_review WHERE CreatedAtMs >= ?", sinceMs)
                .orElse(0L);
        long decided = jdbc.queryLong("SELECT COUNT(*) FROM risk_review"
                + " WHERE DecidedAtMs IS NOT NULL AND DecidedAtMs >= ?", sinceMs).orElse(0L);
        java.util.Map<String, Long> byStatus = new java.util.LinkedHashMap<>();
        for (RiskReview.Status status : RiskReview.Status.values()) {
            if (status.pending()) {
                continue;
            }
            byStatus.put(status.name(), jdbc.queryLong("SELECT COUNT(*) FROM risk_review"
                    + " WHERE Status = ? AND DecidedAtMs >= ?", status.name(), sinceMs).orElse(0L));
        }
        return new Counts(queued, decided, countPending(), byStatus);
    }

    @Override
    public Breakdown breakdownSince(long sinceMs) {
        java.util.Map<String, Long> byLevel = new java.util.LinkedHashMap<>();
        for (String level : LEVELS) {
            long n = jdbc.queryLong("SELECT COUNT(*) FROM risk_review WHERE Level = ? AND CreatedAtMs >= ?",
                    level, sinceMs).orElse(0L);
            if (n > 0) {
                byLevel.put(level, n);
            }
        }
        java.util.Map<String, Long> bySource = new java.util.LinkedHashMap<>();
        for (Object[] row : jdbc.query("SELECT Source, COUNT(*) FROM risk_review"
                        + " WHERE CreatedAtMs >= ? GROUP BY Source ORDER BY 2 DESC",
                rs -> new Object[] { rs.getString(1), rs.getLong(2) }, sinceMs)) {
            bySource.put((String) row[0], (Long) row[1]);
        }
        java.util.Map<String, Long> byGroup = new java.util.LinkedHashMap<>();
        for (Object[] row : jdbc.query("SELECT RiskGroup, COUNT(*) FROM risk_review"
                        + " WHERE CreatedAtMs >= ? GROUP BY RiskGroup ORDER BY 2 DESC",
                rs -> new Object[] { rs.getString(1), rs.getLong(2) }, sinceMs)) {
            byGroup.put((String) row[0], (Long) row[1]);
        }
        return new Breakdown(byLevel, bySource, byGroup);
    }

    private static RiskReview map(ResultSet rs) throws SQLException {
        long decided = rs.getLong("DecidedAtMs");
        Long decidedAtMs = rs.wasNull() ? null : decided;
        return new RiskReview(
                rs.getLong("ReviewId"),
                EntityType.fromCode(rs.getString("EntityType")),
                rs.getString("EntityId"),
                rs.getString("Level"),
                rs.getString("Reason"),
                rs.getString("Signals"),
                RiskReview.Status.valueOf(rs.getString("Status")),
                rs.getString("Source"),
                rs.getLong("CreatedAtMs"),
                decidedAtMs,
                rs.getString("DecidedBy"),
                rs.getString("Decision"),
                RiskGroup.of(rs.getString("RiskGroup")));
    }
}
