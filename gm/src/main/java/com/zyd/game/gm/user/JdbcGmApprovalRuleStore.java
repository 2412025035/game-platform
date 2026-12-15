package com.zyd.game.gm.user;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@code gm_approval_rule} 的 JDBC 实现。
 *
 * <p>读是热路径（每次受理一次），写只有显式的管理操作（导入 / 维护接口）。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态，本类无状态，可跨线程共享。
 */
public final class JdbcGmApprovalRuleStore implements GmApprovalRuleStore {

    private static final String SQL_SELECT_ALL = "SELECT RuleId, ItemType, DefineId, AmountAtLeast,"
            + " AlwaysApprove, Enabled FROM gm_approval_rule ORDER BY RuleId";

    private static final String SQL_DELETE_ALL = "DELETE FROM gm_approval_rule";

    private static final String SQL_INSERT = "INSERT INTO gm_approval_rule"
            + "(ItemType, DefineId, AmountAtLeast, AlwaysApprove, Enabled, UpdatedBy, UpdatedAtMs)"
            + " VALUES(?, ?, ?, ?, ?, ?, ?)";

    private final Jdbc jdbc;

    public JdbcGmApprovalRuleStore(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能为 null（连接池由组合根建，本类不建池）");
        }
        this.jdbc = jdbc;
    }

    @Override
    public List<GmApprovalRule> findAll() {
        return jdbc.query(SQL_SELECT_ALL, JdbcGmApprovalRuleStore::map);
    }

    @Override
    public List<GmApprovalRule> replaceAll(List<GmApprovalRule.Draft> rules, String updatedBy, long nowMs) {
        if (rules == null) {
            throw new IllegalArgumentException("rules 不能为 null（清空请传空列表）");
        }
        if (updatedBy == null || updatedBy.isBlank()) {
            throw new IllegalArgumentException("updatedBy 不能为空：规则改动必须能追到人");
        }
        // 一行规则一个事务没有意义；整表替换才是原子的语义（见接口注释）。
        return jdbc.inTransaction(tx -> {
            tx.update(SQL_DELETE_ALL);
            for (GmApprovalRule.Draft draft : rules) {
                tx.update(SQL_INSERT, draft.itemType(), draft.defineId(), draft.amountAtLeast(),
                        draft.alwaysApprove(), draft.enabled(), updatedBy, nowMs);
            }
            // 回读同一个事务：返回的 id 必须是库真正分配的那个，不能在这里自己编。
            return tx.query(SQL_SELECT_ALL, JdbcGmApprovalRuleStore::map);
        });
    }

    private static GmApprovalRule map(ResultSet rs) throws SQLException {
        int defineId = rs.getInt("DefineId");
        Integer define = rs.wasNull() ? null : defineId;
        long amount = rs.getLong("AmountAtLeast");
        Long amountAtLeast = rs.wasNull() ? null : amount;
        return new GmApprovalRule(
                rs.getLong("RuleId"),
                rs.getString("ItemType"),
                define,
                amountAtLeast,
                rs.getBoolean("AlwaysApprove"),
                rs.getBoolean("Enabled"));
    }
}
