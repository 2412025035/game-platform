package com.zyd.game.misc.mail.outbox;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.misc.mail.MailAttachments;
import com.zyd.game.misc.mail.MailDraft;
import com.zyd.game.misc.mail.MailType;

/**
 * {@link MailOutboxStore} 的 MySQL 实现（表结构见 {@code game-platform/db/schema/13-platform_gm.schema.sql}
 * 的 {@code user_mail_outbox}）。
 *
 * <h2>为什么状态迁移全用条件 UPDATE</h2>
 * 投递器与 GM 撤回是两个进程/线程。若「先查状态再更新」，两边都会通过检查：
 * 一边把 PENDING 投出去，另一边把它标成已撤回 —— 玩家库里有邮件、GM 显示已撤回。
 * 条件 UPDATE 让数据库串行化这一步，{@code affectedRows} 决定谁赢。
 *
 * <p><b>没有显式事务</b>：每条命令都是单语句（游戏服 / GM 侧同一约定）。
 *
 * <p><b>并发</b>：{@link SqlExecutor} 每次调用自借连接，本类无状态。
 */
public final class JdbcGmMailOutboxStore implements MailOutboxStore {

    private static final String ROW_COLUMNS =
            "OutboxId, UserId, MailType, Title, Body, Attachments, Operator, Reason,"
                    + " CreatedAtMs, ExpireAtMs, WithdrawnAtMs,"
                    + " DeliveryStatus, AttemptCount, DeliveredAtMs, LastError";

    private static final String SQL_INSERT =
            "INSERT INTO user_mail_outbox(OutboxId, UserId, MailType, Title, Body, Attachments, Operator,"
                    + " Reason, CreatedAtMs, ExpireAtMs, WithdrawnAtMs, DeliveryStatus)"
                    + " VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, 'PENDING')";

    private static final String SQL_FIND =
            "SELECT " + ROW_COLUMNS + " FROM user_mail_outbox WHERE OutboxId = ?";

    private static final String SQL_LIST_VISIBLE =
            "SELECT " + ROW_COLUMNS + " FROM user_mail_outbox"
                    + " WHERE UserId = ? AND WithdrawnAtMs IS NULL AND ExpireAtMs > ?"
                    + " ORDER BY CreatedAtMs DESC, OutboxId DESC LIMIT ?";

    private static final String SQL_WITHDRAW =
            "UPDATE user_mail_outbox SET WithdrawnAtMs = ?"
                    + " WHERE OutboxId = ? AND DeliveryStatus = 'PENDING' AND WithdrawnAtMs IS NULL";

    private static final String SQL_PENDING =
            "SELECT " + ROW_COLUMNS + " FROM user_mail_outbox"
                    + " WHERE DeliveryStatus = 'PENDING' AND WithdrawnAtMs IS NULL"
                    + " ORDER BY CreatedAtMs ASC, OutboxId ASC LIMIT ?";

    private static final String SQL_DELIVERED_AND_WITHDRAWN =
            "SELECT " + ROW_COLUMNS + " FROM user_mail_outbox"
                    + " WHERE DeliveryStatus = 'DELIVERED' AND WithdrawnAtMs IS NOT NULL"
                    + " ORDER BY OutboxId ASC LIMIT ?";

    private static final String SQL_MARK_DELIVERED =
            "UPDATE user_mail_outbox SET DeliveryStatus = 'DELIVERED', DeliveredAtMs = ?,"
                    + " AttemptCount = AttemptCount + 1, LastError = NULL"
                    + " WHERE OutboxId = ? AND DeliveryStatus = 'PENDING'";

    private static final String SQL_MARK_FAILED =
            "UPDATE user_mail_outbox SET DeliveryStatus = 'FAILED', AttemptCount = AttemptCount + 1,"
                    + " LastError = ? WHERE OutboxId = ? AND DeliveryStatus = 'PENDING'";

    private static final String SQL_RECORD_ATTEMPT =
            "UPDATE user_mail_outbox SET AttemptCount = AttemptCount + 1, LastError = ?"
                    + " WHERE OutboxId = ? AND DeliveryStatus = 'PENDING'";

    private static final String SQL_MARK_WITHDRAWN =
            "UPDATE user_mail_outbox SET DeliveryStatus = 'WITHDRAWN'"
                    + " WHERE OutboxId = ? AND DeliveryStatus = 'DELIVERED'";

    private final SqlExecutor jdbc;

    public JdbcGmMailOutboxStore(SqlExecutor jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc 不能为 null（连接由组合根给）");
    }

    @Override
    public void insert(long outboxId, MailDraft draft) {
        Objects.requireNonNull(draft, "draft 不能为 null");
        if (outboxId <= 0) {
            throw new IllegalArgumentException("outboxId 必须为正：" + outboxId);
        }
        jdbc.update(SQL_INSERT, outboxId, draft.userId(), draft.type().name(), draft.title(),
                draft.body(), MailAttachments.format(draft.attachments()), draft.operator(),
                draft.reason(), draft.createdAtMs(), draft.expireAtMs());
    }

    @Override
    public Optional<OutboxMail> find(long outboxId) {
        return jdbc.queryOne(SQL_FIND, JdbcGmMailOutboxStore::mapRow, outboxId);
    }

    @Override
    public List<OutboxMail> listVisible(long userId, long nowMs, int limit) {
        int effectiveLimit = limit <= 0 ? 100 : limit;
        return jdbc.query(SQL_LIST_VISIBLE, JdbcGmMailOutboxStore::mapRow, userId, nowMs, effectiveLimit);
    }

    @Override
    public boolean withdraw(long outboxId, long nowMs) {
        return jdbc.update(SQL_WITHDRAW, nowMs, outboxId) > 0;
    }

    @Override
    public List<OutboxMail> pending(int limit) {
        return jdbc.query(SQL_PENDING, JdbcGmMailOutboxStore::mapRow, limit <= 0 ? 100 : limit);
    }

    @Override
    public List<OutboxMail> deliveredAndWithdrawn(int limit) {
        return jdbc.query(SQL_DELIVERED_AND_WITHDRAWN, JdbcGmMailOutboxStore::mapRow,
                limit <= 0 ? 100 : limit);
    }

    @Override
    public void markDelivered(long outboxId, long nowMs) {
        jdbc.update(SQL_MARK_DELIVERED, nowMs, outboxId);
    }

    @Override
    public void markFailed(long outboxId, String error) {
        jdbc.update(SQL_MARK_FAILED, truncate(error), outboxId);
    }

    @Override
    public void recordAttempt(long outboxId, String error) {
        jdbc.update(SQL_RECORD_ATTEMPT, truncate(error), outboxId);
    }

    @Override
    public void markWithdrawn(long outboxId, long nowMs) {
        jdbc.update(SQL_MARK_WITHDRAWN, outboxId);
    }

    private static OutboxMail mapRow(ResultSet rs) throws SQLException {
        return new OutboxMail(
                rs.getLong("OutboxId"),
                rs.getLong("UserId"),
                MailType.valueOf(rs.getString("MailType")),
                rs.getString("Title"),
                rs.getString("Body"),
                MailAttachments.parse(rs.getString("Attachments")),
                rs.getString("Operator"),
                rs.getString("Reason"),
                rs.getLong("CreatedAtMs"),
                rs.getLong("ExpireAtMs"),
                nullableLong(rs, "WithdrawnAtMs"),
                rs.getString("DeliveryStatus"),
                rs.getInt("AttemptCount"),
                nullableLong(rs, "DeliveredAtMs"),
                rs.getString("LastError"));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }

    /** {@code LastError} 是 {@code VARCHAR(512)}：超长会让整条 UPDATE 失败（错误本身被吞掉）。 */
    private static String truncate(String error) {
        if (error == null) {
            return null;
        }
        return error.length() <= 512 ? error : error.substring(0, 512);
    }
}
