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
            + " PayloadDigest, RuleSnapshot, PreviewContext, Reason, BatchId, CreatedAtMs, DecidedAtMs";

    /** 包内可见：{@link JdbcGmItemCommandStore#confirmPreview} 在同一事务里复用这条 INSERT。 */
    static final String SQL_INSERT = "INSERT INTO gm_item_approval"
            + "(CommandId, Decision, FinalCommandId, Approver, PayloadDigest, RuleSnapshot, PreviewContext, Reason,"
            + " BatchId, CreatedAtMs, DecidedAtMs) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SQL_FIND_LATEST = "SELECT " + COLUMNS + " FROM gm_item_approval"
            + " WHERE CommandId = ? ORDER BY ApprovalId DESC LIMIT 1";

    /**
     * 最新一条是 PENDING、且该命令没有任何最终决定。
     *
     * <p>用 {@code NOT EXISTS} 而不是「取最新再判」：一条命令可能先 PENDING、
     * 后被最终决定；只看最新行的话，并发写入的中间态（最终行已写、缓存未更新）
     * 会把已决定的命令继续留在队列里。
     */
    private static final String SQL_FIND_PENDING = "SELECT " + COLUMNS + " FROM gm_item_approval a"
            + " WHERE a.Decision = 'PENDING'"
            + " AND a.ApprovalId = (SELECT MAX(b.ApprovalId) FROM gm_item_approval b"
            + " WHERE b.CommandId = a.CommandId)"
            + " AND NOT EXISTS (SELECT 1 FROM gm_item_approval c"
            + " WHERE c.CommandId = a.CommandId AND c.FinalCommandId IS NOT NULL)"
            + " ORDER BY a.ApprovalId ASC LIMIT ?";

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
                approval.payloadDigest(), approval.ruleSnapshot(), encodePreview(approval.preview()),
                approval.reason(), approval.batchId(), approval.createdAtMs(), null);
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
                    approval.ruleSnapshot(), encodePreview(approval.preview()), approval.reason(),
                    approval.batchId(), approval.createdAtMs(), approval.decidedAtMs());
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

    @Override
    public List<GmItemApproval> findPending(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit 必须为正：" + limit);
        }
        return jdbc.query(SQL_FIND_PENDING, JdbcGmItemApprovalStore::map, limit);
    }

    /**
     * 批量写最终决定：一个事务里插完，任何一条冲突都整批回滚（见接口说明）。
     *
     * <p>先整体校验，再逐条插入：校验失败时连事务都不必开。
     */
    @Override
    public void insertFinalAll(List<GmItemApproval> approvals) {
        if (approvals == null || approvals.isEmpty()) {
            throw new IllegalArgumentException("insertFinalAll 至少要有一行");
        }
        for (GmItemApproval approval : approvals) {
            if (approval == null || !approval.decision().isFinal()) {
                throw new IllegalArgumentException("insertFinalAll 只接受最终决定行");
            }
        }
        try {
            jdbc.inTransaction(tx -> {
                for (GmItemApproval approval : approvals) {
                    tx.update(SQL_INSERT, approval.commandId(), approval.decision().name(),
                            approval.finalCommandId(), approval.approver(), approval.payloadDigest(),
                            approval.ruleSnapshot(), encodePreview(approval.preview()), approval.reason(),
                            approval.batchId(), approval.createdAtMs(), approval.decidedAtMs());
                }
                return null;
            });
        } catch (RuntimeException e) {
            if (isDuplicateKey(e)) {
                throw new IllegalStateException("批次里有命令已有最终审批决定（整批已回滚）", e);
            }
            throw e;
        }
    }

    private static boolean isDuplicateKey(Throwable error) {
        String state = error.getMessage() == null ? "" : error.getMessage();
        return state.contains("Duplicate entry") || state.contains("UK_") || state.contains("Uk_");
    }

    /**
     * 预览上下文 → 单列文本：{@code deliveryPath|cacheInstanceId|cacheRevision|definitionDigest}。
     *
     * <p>为什么不拆成四列：它总是一起写、一起读，且只在审批行上有意义；
     * 拆开会让 {@code gm_item_approval} 多出四个「对 PENDING 行永远为 NULL」的列。
     * 各字段的字符集（路径/实例/摘要都只含安全字符）不含 {@code |}，所以拼接无歧义。
     */
    static String encodePreview(GmItemApproval.Preview preview) {
        if (preview == null) {
            return null;
        }
        return preview.deliveryPath() + '|' + preview.cacheInstanceId() + '|'
                + preview.cacheRevision() + '|' + preview.definitionDigest();
    }

    /** 与 {@link #encodePreview} 对称；格式不对按数据损坏抛出，不静默当成「没有上下文」。 */
    static GmItemApproval.Preview decodePreview(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String[] parts = text.split("\\|", -1);
        if (parts.length != 4) {
            throw new IllegalStateException("PreviewContext 格式损坏（需要 4 段）：" + text);
        }
        try {
            return new GmItemApproval.Preview(parts[0], parts[1], Long.parseLong(parts[2]), parts[3]);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("PreviewContext 的修订号不是数字：" + text, e);
        }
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
                decodePreview(rs.getString("PreviewContext")),
                rs.getString("Reason"),
                rs.getString("BatchId"),
                rs.getLong("CreatedAtMs"),
                decidedAtMs);
    }
}
