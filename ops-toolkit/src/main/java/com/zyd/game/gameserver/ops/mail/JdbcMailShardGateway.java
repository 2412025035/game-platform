package com.zyd.game.gameserver.ops.mail;

import java.util.Objects;

import com.zyd.game.jdbc.SqlExecutor;
import com.zyd.game.misc.mail.MailAttachments;
import com.zyd.game.misc.mail.MailIds;
import com.zyd.game.misc.mail.outbox.OutboxMail;

/**
 * {@link MailShardGateway} 的 JDBC 实现：路由到 {@code user_z<originZoneId>} 后执行单条 SQL。
 *
 * <h2>{@code MailId} 在投递时才分配（{@code MAX(MailId)+1}）</h2>
 * 主键是 {@code (UserId, MailId)}，所以「下一个号」就是该用户当前最大值 +1，写在同一条
 * {@code INSERT ... SELECT} 里，不需要全局发号器、也不需要先读后写。
 *
 * <h2>懒删除的判据（改这里之前先读）</h2>
 * 只有<b>附件已领取</b>（{@code ClaimedAtMs IS NOT NULL}）或<b>根本没有附件</b>
 * （{@code Attachments IS NULL / ''}）的邮件可以删。未领取的附件邮件一封都不删 ——
 * 那等于吞掉玩家还没拿到的东西；所以「全是未领取附件邮件」时总数超过上限也照旧保存。
 *
 * <p>已撤回但附件未领取的邮件同样<b>不删</b>：按用户口径「附件一定要已领取」。
 * 若将来要把这类行也纳入，只改 {@link #DELETABLE} 一处。
 *
 * <h2>为什么插入不用 {@code ON DUPLICATE KEY UPDATE}</h2>
 * 这里有两类重复键：{@code (UserId, OutboxId)}（幂等命中，应视为成功）与
 * {@code (UserId, MailId)}（两个投递器并发抢到同一个 {@code MAX+1}，是<b>错误</b>）。
 * {@code ON DUPLICATE KEY UPDATE} 会把后者也吞成「0 行 = 已存在」，于是第二封邮件
 * 静默丢失却记成 DELIVERED。所以先按 {@code OutboxId} 查一次幂等，
 * 再用<b>普通 INSERT</b>：并发抢号会以重复键异常响亮失败，投递器按可重试处理。
 *
 * <p><b>并发</b>：无状态（只持有 router），线程安全性由 router 与数据层决定。
 */
final class JdbcMailShardGateway implements MailShardGateway {

    /** 可删的判据：附件已领取，或压根没有附件。 */
    private static final String DELETABLE =
            "(ClaimedAtMs IS NOT NULL OR Attachments IS NULL OR Attachments = '')";

    private static final String SQL_COUNT_BY_OUTBOX =
            "SELECT COUNT(*) AS Cnt FROM user_mail WHERE UserId = ? AND OutboxId = ?";

    private static final String SQL_COUNT_MAILS =
            "SELECT COUNT(*) AS Cnt FROM user_mail WHERE UserId = ?";

    private static final String SQL_COUNT_DELETABLE =
            "SELECT COUNT(*) AS Cnt FROM user_mail WHERE UserId = ? AND " + DELETABLE;

    /** 删最早的「可删」行；{@code ORDER BY CreatedAtMs, MailId} 让「最早」在时间相同时也可复现。 */
    private static final String SQL_PRUNE =
            "DELETE FROM user_mail WHERE UserId = ? AND " + DELETABLE
                    + " AND (OutboxId IS NULL OR OutboxId <> ?)"
                    + " ORDER BY CreatedAtMs ASC, MailId ASC LIMIT ?";

    private static final String SQL_PRUNE_WITHOUT_EXCLUDE =
            "DELETE FROM user_mail WHERE UserId = ? AND " + DELETABLE
                    + " ORDER BY CreatedAtMs ASC, MailId ASC LIMIT ?";

    /** MailId 由 {@link MailIds} 持久分配；删除旧邮件不会让序号回退。 */
    private static final String SQL_INSERT_FROM_OUTBOX =
            "INSERT INTO user_mail(UserId, MailId, OutboxId, MailType, Title, Body, Attachments,"
                    + " Operator, Reason, CreatedAtMs, ExpireAtMs, ClaimCommandId)"
                    + " VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SQL_WITHDRAW_BY_OUTBOX =
            "UPDATE user_mail SET WithdrawnAtMs = ?"
                    + " WHERE UserId = ? AND OutboxId = ?"
                    + " AND ClaimedAtMs IS NULL AND WithdrawnAtMs IS NULL";

    private final ShardRouter router;

    JdbcMailShardGateway(ShardRouter router) {
        this.router = Objects.requireNonNull(router, "router 不能为 null");
    }

    @Override
    public MailRoute routeOf(long userId) {
        return router.routeOf(userId);
    }

    @Override
    public long countMails(long userId) {
        SqlExecutor shard = router.executorOf(router.routeOf(userId));
        return shard.queryLong(SQL_COUNT_MAILS, userId).orElse(0L);
    }

    @Override
    public long countDeletable(long userId) {
        SqlExecutor shard = router.executorOf(router.routeOf(userId));
        return shard.queryLong(SQL_COUNT_DELETABLE, userId).orElse(0L);
    }

    @Override
    public int pruneToLimit(long userId, int limit, Long excludeOutboxId) {
        if (limit < 1) {
            return 0;
        }
        SqlExecutor shard = router.executorOf(router.routeOf(userId));
        long total = shard.queryLong(SQL_COUNT_MAILS, userId).orElse(0L);
        long excess = total - limit;
        if (excess <= 0) {
            return 0;
        }
        int need = (int) Math.min(excess, Integer.MAX_VALUE);
        if (excludeOutboxId == null) {
            return shard.update(SQL_PRUNE_WITHOUT_EXCLUDE, userId, need);
        }
        return shard.update(SQL_PRUNE, userId, excludeOutboxId, need);
    }

    @Override
    public boolean insertFromOutbox(OutboxMail row) {
        SqlExecutor shard = router.executorOf(router.routeOf(row.userId()));
        // 幂等：同一条受理行已经投过（唯一键 (UserId, OutboxId)）→ 不再插，也不再分配新 MailId。
        long existing = shard.queryLong(SQL_COUNT_BY_OUTBOX, row.userId(), row.outboxId()).orElse(0L);
        if (existing > 0) {
            return false;
        }
        long mailId = MailIds.next(shard, row.userId());
        int affected = shard.update(SQL_INSERT_FROM_OUTBOX,
                row.userId(), mailId, row.outboxId(), row.type().name(), row.title(), row.body(),
                MailAttachments.format(row.attachments()), row.operator(), row.reason(),
                row.createdAtMs(), row.expireAtMs(),
                MailIds.legacyClaimCommandId(row.userId(), mailId));
        return affected > 0;
    }

    @Override
    public boolean withdrawByOutbox(long userId, long outboxId, long withdrawnAtMs) {
        SqlExecutor shard = router.executorOf(router.routeOf(userId));
        return shard.update(SQL_WITHDRAW_BY_OUTBOX, withdrawnAtMs, userId, outboxId) > 0;
    }
}
