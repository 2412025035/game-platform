package com.zyd.game.gm.user;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@code gm_item_approval} 的 JDBC 实现。
 *
 * <p>只增不改：没有 UPDATE / DELETE。最终决定的唯一性由
 * {@code Uk_FinalCommand} 保证（{@code FinalCommandId} 对 PENDING 行为 NULL，
 * MySQL 的唯一索引允许多个 NULL）。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态，本类无状态，可跨线程共享。
 */
public final class JdbcGmItemApprovalStore implements GmItemApprovalStore {

    private static final String COLUMNS = "ApprovalId, CommandId, Decision, FinalCommandId, Approver,"
            + " PayloadDigest, RuleSnapshot, Reason, CreatedAtMs, DecidedAtMs";

    private static final String SQL_INSERT = "INSERT INTO gm_item_approval"
            + "(CommandId, Decision, FinalCommandId, Approver, PayloadDigest, RuleSnapshot, Reason,"
            + " CreatedAtMs, DecidedAtMs) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SQL_FIND_LATEST = "SELECT " + COLUMNS + " FROM gm_item_approval"
            + " WHERE CommandId = ? ORDER BY ApprovalId DESC LIMIT 1";

    private final Jdbc jdbc;

    public JdbcGmItemApprovalStore(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能为 null（连接池由组合根建，本类不建池）");
        }
        this.jdbc = jdbc;
    }

    @Override
    public GmItemApproval insertPending(GmItemApproval approval) {
        if (approval == null || approval.decision() != GmItemApproval.Decision.PENDING) {
            throw new IllegalArgumentException("insertPending 只接受 PENDING 行");
        }
        jdbc.update(SQL_INSERT, approval.commandId(), approval.decision().name(), null, null,
                approval.payloadDigest(), approval.ruleSnapshot(), approval.reason(),
                approval.createdAtMs(), null);
        return approval;
    }

    @Override
    public void insertFinal(GmItemApproval approval) {
        if (approval == null || !approval.decision().isFinal()) {
            throw new IllegalArgumentException("insertFinal 只接受最终决定行");
        }
        try {
            jdbc.update(SQL_INSERT, approval.commandId(), approval.decision().name(),
                    approval.finalCommandId(), approval.approver(), approval.payloadDigest(),
                    approval.ruleSnapshot(), approval.reason(), approval.createdAtMs(),
                    approval.decidedAtMs());
        } catch (RuntimeException e) {
            // 唯一键冲突 = 别人已经批过：这不是数据库故障，而是「审批只有一个赢家」的正常结果。
            if (isDuplicateKey(e)) {
                throw new IllegalStateException("命令 " + approval.commandId() + " 已有最终审批决定", e);
            }
            throw e;
        }
    }

    @Override
    public Optional<GmItemApproval> findLatest(String commandId) {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        List<GmItemApproval> rows = jdbc.query(SQL_FIND_LATEST, JdbcGmItemApprovalStore::map, commandId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private static boolean isDuplicateKey(Throwable error) {
        String state = error.getMessage() == null ? "" : error.getMessage();
        return state.contains("Duplicate entry") || state.contains("UK_") || state.contains("Uk_");
    }

    private static GmItemApproval map(ResultSet rs) throws SQLException {
        long decided = rs.getLong("DecidedAtMs");
        Long decidedAtMs = rs.wasNull() ? null : decided;
        return new GmItemApproval(
                rs.getLong("ApprovalId"),
                rs.getString("CommandId"),
                GmItemApproval.Decision.valueOf(rs.getString("Decision")),
                rs.getString("FinalCommandId"),
                rs.getString("Approver"),
                rs.getString("PayloadDigest"),
                rs.getString("RuleSnapshot"),
                rs.getString("Reason"),
                rs.getLong("CreatedAtMs"),
                decidedAtMs);
    }
}
