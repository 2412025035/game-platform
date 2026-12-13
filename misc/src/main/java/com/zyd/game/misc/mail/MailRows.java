package com.zyd.game.misc.mail;

import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * {@code user_mail} 行映射的<b>唯一出处</b>：{@link JdbcMailboxStore} 与邮件保留清理 CLI 共用。
 *
 * <h2>为什么单独抽出来</h2>
 * 同一个表在两处各写一份映射，最容易漂移的不是列名而是<b>列序与可空性</b>：
 * 两处的 {@code SELECT} 列序不同、或某处把 {@code ReadAtMs} 当成非空读，
 * 都不会编译失败，只会表现为「清理工具导出的归档里已读时间是 0」这种静默错误。
 * 列清单 {@link #COLUMNS} 与 {@link #map} 必须一起改 —— 放在同一个文件里，
 * 改的人一眼就能看到两处。
 *
 * <p><b>并发</b>：无状态，静态方法可并发调用。
 */
public final class MailRows {

    /**
     * {@code SELECT} 的列清单（顺序与 {@link #map} 读取的列一一对应）。
     *
     * <p>是编译期常量，所以可以安全地拼进各处的 SQL 字符串。
     */
    public static final String COLUMNS =
            "MailId, UserId, MailType, Title, Body, Attachments, Operator, Reason,"
                    + " CreatedAtMs, ExpireAtMs, ReadAtMs, ClaimedAtMs, WithdrawnAtMs, ClaimCommandId";

    private MailRows() {
    }

    /**
     * 把结果集当前行映射成 {@link Mail}。
     *
     * @param rs 已定位到一行的结果集（列由 {@link #COLUMNS} 选出）
     */
    public static Mail map(ResultSet rs) throws SQLException {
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
                nullableLong(rs, "WithdrawnAtMs"),
                rs.getString("ClaimCommandId"));
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long value = rs.getLong(column);
        return rs.wasNull() ? null : value;
    }
}
