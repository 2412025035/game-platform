package com.zyd.game.gm.risk;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@code risk_login_deny} 的 JDBC 实现。
 *
 * <p><b>为什么不物理删除</b>：「解除拒绝」是条件更新 {@code RevokedAtMs}，
 * 行留着才能回答「上周是谁把这个号放出来的」。生效判定统一看
 * {@code RevokedAtMs IS NULL AND UntilMs > now}。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态，本类无状态。
 */
public final class JdbcRiskLoginDenyStore implements RiskLoginDenyStore {

    private static final String COLUMNS = "DenyId, RiskGroup, EntityType, EntityId, Reason, Operator,"
            + " UntilMs, CreatedAtMs, RevokedAtMs";

    private final Jdbc jdbc;

    public JdbcRiskLoginDenyStore(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能为 null（连接池由组合根建，本类不建池）");
        }
        this.jdbc = jdbc;
    }

    @Override
    public RiskLoginDeny insert(EntityType entityType, String entityId, String reason, String operator,
                                long untilMs, long createdAtMs) {
        return insert(RiskGroup.DEFAULT, entityType, entityId, reason, operator, untilMs, createdAtMs);
    }

    @Override
    public RiskLoginDeny insert(RiskGroup group, EntityType entityType, String entityId, String reason,
                                String operator, long untilMs, long createdAtMs) {
        RiskGroup g = group == null ? RiskGroup.DEFAULT : group;
        String id = entityType.normalizeId(entityId);
        if (reason == null || reason.isBlank() || reason.length() > 256) {
            throw new IllegalArgumentException("reason 必填且不超过 256 字符");
        }
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("operator 不能为空");
        }
        if (untilMs <= createdAtMs) {
            throw new IllegalArgumentException("截止时刻必须晚于现在：" + untilMs);
        }
        long denyId = jdbc.insertAndReturnId("INSERT INTO risk_login_deny"
                        + "(RiskGroup, EntityType, EntityId, Reason, Operator, UntilMs, CreatedAtMs)"
                        + " VALUES(?, ?, ?, ?, ?, ?, ?)",
                g.name(), entityType.code(), id, reason, operator, untilMs, createdAtMs);
        if (denyId <= 0) {
            throw new IllegalStateException("risk_login_deny 插入后没有拿到自增 id");
        }
        return find(denyId).orElseThrow(() -> new IllegalStateException("刚写入的拒绝 " + denyId + " 读不到"));
    }

    @Override
    public Optional<RiskLoginDeny> find(long denyId) {
        return jdbc.queryOne("SELECT " + COLUMNS + " FROM risk_login_deny WHERE DenyId = ?",
                JdbcRiskLoginDenyStore::map, denyId);
    }

    @Override
    public List<RiskLoginDeny> findActive(EntityType entityType, String entityId, long nowMs) {
        String id = entityType.normalizeId(entityId);
        return jdbc.query("SELECT " + COLUMNS + " FROM risk_login_deny"
                        + " WHERE EntityType = ? AND EntityId = ? AND RevokedAtMs IS NULL AND UntilMs > ?"
                        + " ORDER BY UntilMs DESC",
                JdbcRiskLoginDenyStore::map, entityType.code(), id, nowMs);
    }

    @Override
    public int revokeActive(EntityType entityType, String entityId, long revokedAtMs) {
        String id = entityType.normalizeId(entityId);
        return jdbc.update("UPDATE risk_login_deny SET RevokedAtMs = ?"
                        + " WHERE EntityType = ? AND EntityId = ? AND RevokedAtMs IS NULL AND UntilMs > ?",
                revokedAtMs, entityType.code(), id, revokedAtMs);
    }

    @Override
    public List<RiskLoginDeny> list(int limit) {
        if (limit <= 0 || limit > 500) {
            throw new IllegalArgumentException("limit 必须在 1..500：" + limit);
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM risk_login_deny ORDER BY DenyId DESC LIMIT ?",
                JdbcRiskLoginDenyStore::map, limit);
    }

    private static RiskLoginDeny map(ResultSet rs) throws SQLException {
        long revoked = rs.getLong("RevokedAtMs");
        Long revokedAtMs = rs.wasNull() ? null : revoked;
        return new RiskLoginDeny(
                rs.getLong("DenyId"),
                EntityType.fromCode(rs.getString("EntityType")),
                rs.getString("EntityId"),
                rs.getString("Reason"),
                rs.getString("Operator"),
                rs.getLong("UntilMs"),
                rs.getLong("CreatedAtMs"),
                revokedAtMs,
                RiskGroup.of(rs.getString("RiskGroup")));
    }
}
