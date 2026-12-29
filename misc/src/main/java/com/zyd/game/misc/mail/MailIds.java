package com.zyd.game.misc.mail;

import java.util.Objects;
import java.util.OptionalLong;

import com.zyd.game.jdbc.SqlExecutor;

/**
 * 玩家邮箱内 {@code MailId} 的持久分配器。
 *
 * <p><b>为什么不用 {@code MAX(MailId)+1}</b>：邮件会被懒删除或定期清理，最大值可能回退；
 * 复用旧 id 会让 {@code mail:<userId>:<mailId>} 与 {@code user_item_command} 里的历史命令相撞。
 * 这里只推进 {@code user_mail_seq.NextMailId}，删除邮件不影响它，因此最多产生空洞，绝不复用。
 *
 * <p><b>并发</b>：跨进程用条件 UPDATE 占号；冲突后重读重试。初始化允许两个写者同时发生，
 * 用 {@code ON DUPLICATE KEY UPDATE} 收敛到同一行。调用方必须保证同一分片的数据层指向正确的库。
 */
public final class MailIds {

    private static final String SQL_SELECT =
            "SELECT NextMailId FROM user_mail_seq WHERE UserId = ?";

    /** 只在序号行缺失时用当前最大邮件号初始化；已存在时绝不回退。 */
    private static final String SQL_INIT =
            "INSERT INTO user_mail_seq(UserId, NextMailId)"
                    + " SELECT ?, COALESCE(MAX(MailId), 0) + 1 FROM user_mail WHERE UserId = ?"
                    + " ON DUPLICATE KEY UPDATE UserId = VALUES(UserId)";

    private static final String SQL_CAS =
            "UPDATE user_mail_seq SET NextMailId = NextMailId + 1"
                    + " WHERE UserId = ? AND NextMailId = ?";

    private static final int MAX_ATTEMPTS = 256;

    private MailIds() {
    }

    /**
     * 领取命令身份的<b>唯一</b>格式：{@code mail:<userId>:<mailId>}。
     *
     * <p><b>为什么必须带 userId</b>：{@code MailId} 是「该用户邮箱内的序号」
     * （主键 {@code (UserId, MailId)}），两个用户都会有 {@code mailId=1}。
     * 只写 {@code mail:<mailId>} 会让两个人的领取在 {@code user_item_command}（主键全局唯一）
     * 里撞成同一条命令 —— 后一个玩家会被判成「已经领过」，奖励静默不发。
     *
     * <p>投递时把这个值持久化进 {@code user_mail.ClaimCommandId}；领取时优先用持久化的那份
     * （{@link Mail#claimCommandId()}），只有旧行没有该列值时才会现算。
     */
    public static String claimCommandId(long userId, long mailId) {
        return "mail:" + userId + ":" + mailId;
    }

    /**
     * 为该用户分配一个新的、永不随邮件删除而复用的 MailId。
     *
     * @throws IllegalStateException 序号非法或连续 CAS 失败
     */
    public static long next(SqlExecutor jdbc, long userId) {
        Objects.requireNonNull(jdbc, "jdbc");
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        boolean initialized = false;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            OptionalLong current = jdbc.queryLong(SQL_SELECT, userId);
            if (current.isEmpty()) {
                if (initialized) {
                    throw new IllegalStateException("user_mail_seq 初始化后仍查不到行：userId=" + userId);
                }
                jdbc.update(SQL_INIT, userId, userId);
                initialized = true;
                continue;
            }
            long next = current.getAsLong();
            if (next <= 0) {
                throw new IllegalStateException("user_mail_seq.NextMailId 必须为正：userId=" + userId
                        + " next=" + next + "。先修数据，不允许从 0 发号");
            }
            if (jdbc.update(SQL_CAS, userId, next) == 1) {
                return next;
            }
        }
        throw new IllegalStateException("连续 " + MAX_ATTEMPTS + " 次抢占邮件序号失败：userId=" + userId
                + "（是否有多个旧版写入端仍在使用 MAX+1？）");
    }
}
