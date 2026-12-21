package com.zyd.game.gm.risk;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@code risk_whitelist} 的 JDBC 实现。
 *
 * <p>撤销是条件更新（{@code WHERE WhitelistId = ? AND RevokedAtMs IS NULL}）：
 * 两次撤销只有一次成功，第二次会得到 {@code false} 而不是静默覆盖时间戳。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态，本类无状态。
 */
public final class JdbcRiskWhitelistStore implements RiskWhitelistStore {

    private static final String COLUMNS = "WhitelistId, TargetType, TargetValue, Environment, Reason,"
            + " Operator, ExpireAtMs, CreatedAtMs, RevokedAtMs";

    private final Jdbc jdbc;

    public JdbcRiskWhitelistStore(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能为 null（连接池由组合根建，本类不建池）");
        }
        this.jdbc = jdbc;
    }

    @Override
    public RiskWhitelistEntry insert(EntityType targetType, String targetValue, String environment,
                                     String reason, String operator, long expireAtMs, long createdAtMs) {
        if (targetType == null) {
            throw new IllegalArgumentException("targetType 不能为空");
        }
        String value = targetType.normalizeId(targetValue);
        if (environment == null || environment.isBlank() || environment.length() > 16) {
            throw new IllegalArgumentException("environment 必填且不超过 16 字符");
        }
        if (reason == null || reason.isBlank() || reason.length() > 512) {
            throw new IllegalArgumentException("reason 必填且不超过 512 字符");
        }
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("operator 不能为空");
        }
        if (expireAtMs <= createdAtMs) {
            throw new IllegalArgumentException("到期时刻必须晚于现在：" + expireAtMs);
        }
        long id = jdbc.insertAndReturnId("INSERT INTO risk_whitelist"
                        + "(TargetType, TargetValue, Environment, Reason, Operator, ExpireAtMs, CreatedAtMs)"
                        + " VALUES(?, ?, ?, ?, ?, ?, ?)",
                targetType.code(), value, environment, reason, operator, expireAtMs, createdAtMs);
        if (id <= 0) {
            throw new IllegalStateException("risk_whitelist 插入后没有拿到自增 id");
        }
        return find(id).orElseThrow(() -> new IllegalStateException("刚写入的白名单 " + id + " 读不到"));
    }

    @Override
    public boolean revoke(long whitelistId, long revokedAtMs) {
        return jdbc.update("UPDATE risk_whitelist SET RevokedAtMs = ?"
                + " WHERE WhitelistId = ? AND RevokedAtMs IS NULL", revokedAtMs, whitelistId) > 0;
    }

    @Override
    public Optional<RiskWhitelistEntry> find(long whitelistId) {
        return jdbc.queryOne("SELECT " + COLUMNS + " FROM risk_whitelist WHERE WhitelistId = ?",
                JdbcRiskWhitelistStore::map, whitelistId);
    }

    @Override
    public List<RiskWhitelistEntry> findActive(EntityType targetType, String targetValue,
                                               String environment, long nowMs) {
        String value = targetType.normalizeId(targetValue);
        return jdbc.query("SELECT " + COLUMNS + " FROM risk_whitelist"
                        + " WHERE TargetType = ? AND TargetValue = ? AND Environment = ?"
                        + " AND RevokedAtMs IS NULL AND ExpireAtMs > ?"
                        + " ORDER BY WhitelistId DESC",
                JdbcRiskWhitelistStore::map, targetType.code(), value, environment, nowMs);
    }

    @Override
    public List<RiskWhitelistEntry> list(int limit) {
        if (limit <= 0 || limit > 500) {
            throw new IllegalArgumentException("limit 必须在 1..500：" + limit);
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM risk_whitelist ORDER BY WhitelistId DESC LIMIT ?",
                JdbcRiskWhitelistStore::map, limit);
    }

    private static RiskWhitelistEntry map(ResultSet rs) throws SQLException {
        long revoked = rs.getLong("RevokedAtMs");
        Long revokedAtMs = rs.wasNull() ? null : revoked;
        return new RiskWhitelistEntry(
                rs.getLong("WhitelistId"),
                EntityType.fromCode(rs.getString("TargetType")),
                rs.getString("TargetValue"),
                rs.getString("Environment"),
                rs.getString("Reason"),
                rs.getString("Operator"),
                rs.getLong("ExpireAtMs"),
                rs.getLong("CreatedAtMs"),
                revokedAtMs);
    }
}
