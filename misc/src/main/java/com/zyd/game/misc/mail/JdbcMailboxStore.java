package com.zyd.game.misc.mail;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@link MailboxStore} 的 MySQL 实现（表结构见 {@code platform/db/14-platform-mail.sql}）。
 *
 * <h2>三处条件 UPDATE 是全类的重点</h2>
 * <ul>
 *   <li>{@link #claim}：{@code WHERE ClaimedAtMs IS NULL AND WithdrawnAtMs IS NULL AND ExpireAtMs > ?}
 *       —— 返回 1 才轮到调用方发物品；返回 0 说明别人先领了 / 已撤回 / 已过期；</li>
 *   <li>{@link #withdraw}：{@code WHERE ClaimedAtMs IS NULL AND WithdrawnAtMs IS NULL}
 *       —— 已领取的邮件不能撤回（撤回已领取等于扣款，那是另一条命令）；</li>
 *   <li>{@link #markRead}：{@code WHERE ReadAtMs IS NULL AND WithdrawnAtMs IS NULL}
 *       —— 只记<b>首次</b>已读；已读的再标一次返回 1（幂等），时间不变。</li>
 * </ul>
 * 判据一律用 {@code affectedRows}，不使用「先 SELECT 再 UPDATE」：后者在并发下
 * 两个请求都会通过检查，各自认为成功（重复发放/重复撤回）。
 *
 * <p><b>没有显式事务</b>：每条命令都是单语句，符合游戏服约定（见
 * {@code .github/copilot-instructions.md} §八）。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态，本类无状态，可跨线程共享。
 */
public final class JdbcMailboxStore implements MailboxStore {

    /** {@link #listVisible} 的默认条数（与邮箱上限同量级，避免一次把整箱拉出来）。 */
    static final int DEFAULT_LIMIT = 100;

    private static final String SQL_INSERT =
            "INSERT INTO gm_mail(MailId, UserId, MailType, Title, Body, Attachments, Operator, Reason,"
                    + " CreatedAtMs, ExpireAtMs) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SQL_LIST_VISIBLE =
            "SELECT MailId, UserId, MailType, Title, Body, Attachments, Operator, Reason,"
                    + " CreatedAtMs, ExpireAtMs, ReadAtMs, ClaimedAtMs, WithdrawnAtMs"
                    + " FROM gm_mail"
                    + " WHERE UserId = ? AND WithdrawnAtMs IS NULL AND ExpireAtMs > ?"
                    + " ORDER BY CreatedAtMs DESC, MailId DESC LIMIT ?";

    private static final String SQL_COUNT_UNCLAIMED =
            "SELECT COUNT(*) AS Cnt FROM gm_mail"
                    + " WHERE UserId = ? AND ClaimedAtMs IS NULL AND WithdrawnAtMs IS NULL"
                    + " AND ExpireAtMs > ?";

    private static final String SQL_FIND =
            "SELECT MailId, UserId, MailType, Title, Body, Attachments, Operator, Reason,"
                    + " CreatedAtMs, ExpireAtMs, ReadAtMs, ClaimedAtMs, WithdrawnAtMs"
                    + " FROM gm_mail WHERE MailId = ?";

    private static final String SQL_MARK_READ =
            "UPDATE gm_mail SET ReadAtMs = ?"
                    + " WHERE MailId = ? AND UserId = ? AND ReadAtMs IS NULL AND WithdrawnAtMs IS NULL";

    private static final String SQL_CLAIM =
            "UPDATE gm_mail SET ClaimedAtMs = ?, ClaimCommandId = ?"
                    + " WHERE MailId = ? AND UserId = ? AND ClaimedAtMs IS NULL"
                    + " AND WithdrawnAtMs IS NULL AND ExpireAtMs > ?";

    private static final String SQL_WITHDRAW =
            "UPDATE gm_mail SET WithdrawnAtMs = ?"
                    + " WHERE MailId = ? AND ClaimedAtMs IS NULL AND WithdrawnAtMs IS NULL";

    private final Jdbc jdbc;

    public JdbcMailboxStore(Jdbc jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc 不能为 null（连接由组合根给，本模块不建池）");
    }

    @Override
    public void insert(Mail mail) {
        Objects.requireNonNull(mail, "mail 不能为 null");
        // 显式写 MailId：不用自增（自增会强迫「插入后立刻回读 id」，那条写入就没法批量刷库）。
        // 不接住 insertAndReturnId 的返回值 —— 这里根本不需要它。
        jdbc.update(SQL_INSERT, mail.mailId(), mail.userId(), mail.type().name(), mail.title(),
                mail.body(), MailAttachments.format(mail.attachments()), mail.operator(),
                mail.reason(), mail.createdAtMs(), mail.expireAtMs());
    }

    @Override
    public List<Mail> listVisible(long userId, long nowMs, int limit) {
        int effectiveLimit = limit <= 0 ? DEFAULT_LIMIT : limit;
        return jdbc.query(SQL_LIST_VISIBLE, JdbcMailboxStore::mapMail, userId, nowMs, effectiveLimit);
    }

    @Override
    public int countUnclaimed(long userId, long nowMs) {
        List<Integer> counts = jdbc.query(SQL_COUNT_UNCLAIMED, rs -> rs.getInt("Cnt"), userId, nowMs);
        return counts.isEmpty() ? 0 : counts.get(0);
    }

    @Override
    public Optional<Mail> find(long mailId) {
        return jdbc.queryOne(SQL_FIND, JdbcMailboxStore::mapMail, mailId);
    }

    @Override
    public boolean markRead(long mailId, long userId, long nowMs) {
        int affected = jdbc.update(SQL_MARK_READ, nowMs, mailId, userId);
        if (affected > 0) {
            return true;
        }
        // 已读过的再标一次也算成功（幂等）：判据是「这封邮件此刻归这个用户且未被撤回」。
        return find(mailId)
                .filter(mail -> mail.userId() == userId && !mail.withdrawn())
                .isPresent();
    }

    @Override
    public boolean claim(long mailId, long userId, long nowMs) {
        // 条件 UPDATE 决定成败：affectedRows=1 才是「本次抢到」。
        int affected = jdbc.update(SQL_CLAIM, nowMs, "mail:" + mailId, mailId, userId, nowMs);
        return affected > 0;
    }

    @Override
    public boolean withdraw(long mailId, long nowMs) {
        return jdbc.update(SQL_WITHDRAW, nowMs, mailId) > 0;
    }

    private static Mail mapMail(ResultSet rs) throws SQLException {
        return new Mail(
                rs.getLong("MailId"),
                rs.getLong("UserId"),
                MailType.valueOf(rs.getString("MailType")),
                rs.getString("Title"),
                rs.getString("Body"),
                MailAttachments.parse(rs.getString("Attachments")),
                rs.getString("Operator"),
                rs.getString("Reason"),
                rs.getLong("CreatedAtMs"),
                rs.getLong("ExpireAtMs"),
                nullableLong(rs, "ReadAtMs"),
                nullableLong(rs, "ClaimedAtMs"),
                nullableLong(rs, "WithdrawnAtMs"));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
