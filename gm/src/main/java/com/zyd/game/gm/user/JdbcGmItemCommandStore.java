package com.zyd.game.gm.user;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@code gm_item_command} 的 JDBC 实现（{@code game-platform/db/schema/13-platform_gm.schema.sql}）。
 *
 * <p>每条操作都是<b>一条语句</b>：GM 不持有显式事务（与游戏服同一取向，见
 * {@code archive/plans/done/reliable-delivery-design-2026-11-24.md} §3.1）—— 需要原子性的地方用
 * 「带条件的单条 UPDATE」，而不是「先查再改」。
 *
 * <p><b>为什么 {@link #claimForDispatch} 不用 {@code SELECT ... FOR UPDATE}</b>：
 * 那需要事务把连接占住两个往返，而这里要的只是「同一时刻只有一方能从可派发状态领走」。
 * 条件更新本身就是原子的，受影响行数就是判据（{@code 1} = 领到了）。
 * 注意：{@code ON DUPLICATE KEY UPDATE} 与「值没变」的情形会让受影响行数出现 2/0 之类的
 * 反直觉值（见 {@code user_item_command} 的坑），所以这里用普通 {@code UPDATE}，
 * 并把 {@code UpdatedAtMs} 一并改写 —— 领到就一定是一次真实变更。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态，本类无状态，可跨线程共享。
 */
public final class JdbcGmItemCommandStore implements GmItemCommandStore {

    private static final String COLUMNS = "CommandId, Operator, UserId, Reason, ItemsText, PayloadDigest,"
            + " Status, ResultCode, ResultDetail, AttemptCount, CreatedAtMs, UpdatedAtMs,"
            + " DeliveryPath, PreviewDigest, PreviewResult, PreviewContext, PreviewExpiresAtMs, ConfirmedAtMs,"
            + " RevisionBefore, RevisionAfter";

    private static final String SQL_INSERT = "INSERT INTO gm_item_command"
            + "(" + COLUMNS + ", DispatchedAtMs, FinishedAtMs)"
            + " VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, NULL)";

    private static final String SQL_SELECT = "SELECT " + COLUMNS + " FROM gm_item_command WHERE CommandId = ?";

    /** 预览确认：PREVIEW → ACCEPTED；摘要不符、已过期或已被确认都不会命中。 */
    private static final String SQL_CONFIRM_PREVIEW = "UPDATE gm_item_command"
            + " SET Status = 'ACCEPTED', ConfirmedAtMs = ?, UpdatedAtMs = ?"
            + " WHERE CommandId = ? AND Status = 'PREVIEW' AND PreviewDigest = ?"
            + " AND PreviewExpiresAtMs >= ?";

    /** 过期封口：PREVIEW → EXPIRED（未派发过，确定无副作用）。 */
    private static final String SQL_EXPIRE_PREVIEW = "UPDATE gm_item_command"
            + " SET Status = 'EXPIRED', ResultCode = 'PREVIEW_EXPIRED',"
            + " ResultDetail = '预览已过期，未确认执行；请重新预览', UpdatedAtMs = ?, FinishedAtMs = ?"
            + " WHERE CommandId = ? AND Status = 'PREVIEW' AND PreviewExpiresAtMs < ?";

    /**
     * 领取派发权。
     *
     * <p>{@code DispatchedAtMs < ?} 对 {@code NULL} 不成立（三值逻辑），所以
     * 「状态是 PROCESSING 但没写过派发时刻」这种异常行不会被重新领取 —— 失败方向是
     * 「卡住、需要人看」，不是「再发一次」。
     */
    private static final String SQL_CLAIM = "UPDATE gm_item_command"
            + " SET Status = 'PROCESSING', AttemptCount = AttemptCount + 1,"
            + " DispatchedAtMs = ?, UpdatedAtMs = ?"
            + " WHERE CommandId = ? AND (Status IN ('ACCEPTED', 'UNKNOWN')"
            + " OR (Status = 'PROCESSING' AND DispatchedAtMs < ?))";

    private static final String SQL_FINISH_FINAL = "UPDATE gm_item_command"
            + " SET Status = ?, ResultCode = ?, ResultDetail = ?,"
            + " RevisionBefore = COALESCE(RevisionBefore, ?), RevisionAfter = COALESCE(RevisionAfter, ?),"
            + " UpdatedAtMs = ?, FinishedAtMs = ?"
            + " WHERE CommandId = ?";

    private static final String SQL_FINISH_OPEN = "UPDATE gm_item_command"
            + " SET Status = ?, ResultCode = ?, ResultDetail = ?,"
            + " RevisionBefore = COALESCE(RevisionBefore, ?), RevisionAfter = COALESCE(RevisionAfter, ?),"
            + " UpdatedAtMs = ?, FinishedAtMs = NULL"
            + " WHERE CommandId = ?";

    private static final String SQL_UNFINISHED = "SELECT " + COLUMNS + " FROM gm_item_command"
            + " WHERE Status IN ('ACCEPTED', 'PROCESSING', 'UNKNOWN')"
            + " ORDER BY UpdatedAtMs ASC LIMIT ?";

    private static final String SQL_COUNT_BY_STATUS = "SELECT COUNT(*) FROM gm_item_command WHERE Status = ?";

    private static final String SQL_OLDEST_UNFINISHED = "SELECT MIN(CreatedAtMs) FROM gm_item_command"
            + " WHERE Status IN ('ACCEPTED', 'PROCESSING', 'UNKNOWN')";

    private final Jdbc jdbc;

    public JdbcGmItemCommandStore(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能为 null（连接池由组合根建，本类不建池）");
        }
        this.jdbc = jdbc;
    }

    @Override
    public Optional<GmItemCommand> find(String commandId) {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        List<GmItemCommand> rows = jdbc.query(SQL_SELECT, JdbcGmItemCommandStore::map, commandId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    @Override
    public void insert(GmItemCommand command) {
        if (command == null) {
            throw new IllegalArgumentException("command 不能为 null");
        }
        jdbc.update(SQL_INSERT,
                command.commandId(),
                command.operator(),
                command.userId(),
                command.reason(),
                GmItemCommandText.encode(command.items()),
                command.payloadDigest(),
                command.status().name(),
                command.resultCode(),
                command.resultDetail(),
                command.attemptCount(),
                command.createdAtMs(),
                command.updatedAtMs(),
                command.deliveryPath(),
                command.previewDigest(),
                command.previewResult(),
                command.previewContext(),
                command.previewExpiresAtMs(),
                command.confirmedAtMs(),
                command.revisionBefore(),
                command.revisionAfter());
    }

    @Override
    public boolean confirmPreview(String commandId, String previewDigest, long nowMs) {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        if (previewDigest == null || !previewDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("previewDigest 必须是 64 位小写十六进制（sha256）：" + previewDigest);
        }
        return jdbc.update(SQL_CONFIRM_PREVIEW, nowMs, nowMs, commandId, previewDigest, nowMs) > 0;
    }

    @Override
    public boolean expirePreview(String commandId, long nowMs) {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        return jdbc.update(SQL_EXPIRE_PREVIEW, nowMs, nowMs, commandId, nowMs) > 0;
    }

    @Override
    public boolean claimForDispatch(String commandId, long nowMs, long leaseMs) {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        if (leaseMs <= 0) {
            throw new IllegalArgumentException("leaseMs 必须为正：" + leaseMs);
        }
        return jdbc.update(SQL_CLAIM, nowMs, nowMs, commandId, nowMs - leaseMs) > 0;
    }

    @Override
    public void finish(String commandId, GmItemCommandStatus status, String resultCode, String resultDetail,
                       long nowMs) {
        finish(commandId, status, resultCode, resultDetail, null, null, nowMs);
    }

    @Override
    public void finish(String commandId, GmItemCommandStatus status, String resultCode, String resultDetail,
                       Long revisionBefore, Long revisionAfter, long nowMs) {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        if (status == null) {
            throw new IllegalArgumentException("status 不能为空");
        }
        String detail = resultDetail;
        if (detail != null && detail.length() > GmItemCommand.MAX_RESULT_DETAIL_CHARS) {
            detail = detail.substring(0, GmItemCommand.MAX_RESULT_DETAIL_CHARS);
        }
        if (status.isFinal()) {
            jdbc.update(SQL_FINISH_FINAL, status.name(), resultCode, detail,
                    revisionBefore, revisionAfter, nowMs, nowMs, commandId);
        } else {
            // UNKNOWN 不是定案：不写 FinishedAtMs，恢复流程还要按原身份再查。
            jdbc.update(SQL_FINISH_OPEN, status.name(), resultCode, detail,
                    revisionBefore, revisionAfter, nowMs, commandId);
        }
    }

    @Override
    public List<GmItemCommand> findUnfinished(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit 必须为正：" + limit);
        }
        return jdbc.query(SQL_UNFINISHED, JdbcGmItemCommandStore::map, limit);
    }

    @Override
    public long countByStatus(GmItemCommandStatus status) {
        if (status == null) {
            throw new IllegalArgumentException("status 不能为空");
        }
        List<Long> rows = jdbc.query(SQL_COUNT_BY_STATUS, rs -> rs.getLong(1), status.name());
        return rows.isEmpty() ? 0L : rows.get(0);
    }

    @Override
    public long oldestUnfinishedCreatedAtMs() {
        List<Long> rows = jdbc.query(SQL_OLDEST_UNFINISHED, rs -> {
            long value = rs.getLong(1);
            return rs.wasNull() ? 0L : value;
        });
        return rows.isEmpty() ? 0L : rows.get(0);
    }

    private static GmItemCommand map(ResultSet rs) throws SQLException {
        return new GmItemCommand(
                rs.getString("CommandId"),
                rs.getString("Operator"),
                rs.getLong("UserId"),
                rs.getString("Reason"),
                GmItemCommandText.decode(rs.getString("ItemsText")),
                rs.getString("PayloadDigest"),
                GmItemCommandStatus.valueOf(rs.getString("Status")),
                rs.getString("ResultCode"),
                rs.getString("ResultDetail"),
                rs.getInt("AttemptCount"),
                rs.getLong("CreatedAtMs"),
                rs.getLong("UpdatedAtMs"),
                rs.getString("DeliveryPath"),
                rs.getString("PreviewDigest"),
                rs.getString("PreviewResult"),
                rs.getString("PreviewContext"),
                nullableLong(rs, "PreviewExpiresAtMs"),
                nullableLong(rs, "ConfirmedAtMs"),
                nullableLong(rs, "RevisionBefore"),
                nullableLong(rs, "RevisionAfter"));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
