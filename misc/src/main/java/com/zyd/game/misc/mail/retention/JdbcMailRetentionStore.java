package com.zyd.game.misc.mail.retention;

import java.util.List;
import java.util.Objects;

import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailRows;

/**
 * {@link MailRetentionStore} 的 MySQL 实现。
 *
 * <h2>删除语句为什么都带 {@code ExpireAtMs <= ?}</h2>
 * 调用方已经筛过一遍，这里再判一次不是重复劳动：归档模式下「读一批 → 写归档文件 → 按 id 删」
 * 中间隔着一次磁盘 I/O，这期间行可能被别处改动。条件写在 SQL 里，
 * 「只删确实已过保留期」就由数据库保证，不依赖调用方的时序假设。
 *
 * <h2>批量删除用 {@code LIMIT}，不用「一次删光」</h2>
 * 一次删几万行会长时间持有行锁与大量 undo，期间 GM 发信、玩家领取都可能被拖住。
 * 按批删除把锁范围压到一批之内；工具本身会循环到删完。
 *
 * <p><b>并发</b>：{@link SqlExecutor} 无状态，本类无状态，可跨线程共享。
 */
public final class JdbcMailRetentionStore implements MailRetentionStore {

    private final SqlExecutor jdbc;

    /**
     * @param jdbc 邮件库的数据层（**某个玩家分片** {@code user_z<originZoneId>}：清理要逐库跑）
     */
    public JdbcMailRetentionStore(SqlExecutor jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc 不能为 null（连接由组合根给，本模块不建池）");
    }

    @Override
    public RetentionCounts countEligible(long cutoffMs, Long userId) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) AS Total,")
                .append(" COALESCE(SUM(CASE WHEN ClaimedAtMs IS NOT NULL THEN 1 ELSE 0 END), 0) AS Claimed,")
                .append(" COALESCE(SUM(CASE WHEN WithdrawnAtMs IS NOT NULL THEN 1 ELSE 0 END), 0) AS Withdrawn,")
                .append(" COALESCE(SUM(CASE WHEN ClaimedAtMs IS NULL AND WithdrawnAtMs IS NULL THEN 1 ELSE 0 END), 0)")
                .append(" AS Unclaimed")
                .append(" FROM user_mail WHERE ExpireAtMs <= ?");
        List<RetentionCounts> rows;
        if (userId == null) {
            rows = jdbc.query(sql.toString(), rs -> new RetentionCounts(
                    rs.getLong("Total"), rs.getLong("Claimed"),
                    rs.getLong("Withdrawn"), rs.getLong("Unclaimed")), cutoffMs);
        } else {
            sql.append(" AND UserId = ?");
            rows = jdbc.query(sql.toString(), rs -> new RetentionCounts(
                    rs.getLong("Total"), rs.getLong("Claimed"),
                    rs.getLong("Withdrawn"), rs.getLong("Unclaimed")), cutoffMs, userId);
        }
        return rows.isEmpty() ? new RetentionCounts(0, 0, 0, 0) : rows.get(0);
    }

    @Override
    public List<Mail> scanEligible(long cutoffMs, Long userId, int limit) {
        String sql = "SELECT " + MailRows.COLUMNS + " FROM user_mail WHERE ExpireAtMs <= ?"
                + (userId == null ? "" : " AND UserId = ?")
                + " ORDER BY UserId, MailId LIMIT ?";
        if (userId == null) {
            return jdbc.query(sql, MailRows::map, cutoffMs, limit);
        }
        return jdbc.query(sql, MailRows::map, cutoffMs, userId, limit);
    }

    @Override
    public int deleteEligibleByMails(long cutoffMs, List<Mail> mails) {
        if (mails == null || mails.isEmpty()) {
            return 0;
        }
        // 行构造器 (UserId, MailId) IN ((?,?),(?,?))：MailId 只在用户内唯一，只按它会删到别人的同号邮件。
        StringBuilder sql = new StringBuilder("DELETE FROM user_mail WHERE (UserId, MailId) IN (");
        for (int i = 0; i < mails.size(); i++) {
            if (i > 0) {
                sql.append(',');
            }
            sql.append("(?, ?)");
        }
        sql.append(") AND ExpireAtMs <= ?");
        Object[] args = new Object[mails.size() * 2 + 1];
        int index = 0;
        for (Mail mail : mails) {
            args[index++] = mail.userId();
            args[index++] = mail.mailId();
        }
        args[index] = cutoffMs;
        return jdbc.update(sql.toString(), args);
    }

    @Override
    public int deleteEligibleBatch(long cutoffMs, Long userId, int limit) {
        String sql = "DELETE FROM user_mail WHERE ExpireAtMs <= ?"
                + (userId == null ? "" : " AND UserId = ?")
                + " LIMIT ?";
        if (userId == null) {
            return jdbc.update(sql, cutoffMs, limit);
        }
        return jdbc.update(sql, cutoffMs, userId, limit);
    }
}
