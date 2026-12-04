package com.zyd.game.misc.mail.retention;

import java.util.List;

import com.zyd.game.misc.mail.Mail;

/**
 * <b>邮件保留清理的存储端口</b>：统计、扫描与删除都只认「到期时刻 &lt;= 截止时刻」这一条判据。
 *
 * <h2>为什么删除要分「按批」与「按 id 列表」两种</h2>
 * <ul>
 *   <li>不归档时用 {@link #deleteEligibleBatch}：一条 {@code DELETE ... LIMIT n} 删掉一批，
 *       不需要先把整批读出来；</li>
 *   <li>归档时用 {@link #scanEligible} + {@link #deleteEligibleByMails}：必须<b>先读后删</b>，
 *       而且删的正是刚才写进归档文件的那几行 —— 用「行」删除，归档与删除之间不会错位
 *       （{@code MailId} 只在用户内唯一，所以删除条件必须带 {@code UserId}）。</li>
 * </ul>
 *
 * <h2>为什么所有方法都带截止时刻</h2>
 * 删除条件在 SQL 里再判一次（{@code AND ExpireAtMs <= ?}），而不是只信调用方筛选的结果：
 * 归档与删除之间隔了一次磁盘写入，这期间即使有行被别处改动，
 * 「只删确实已过保留期」这条也不会被破坏。
 *
 * <p><b>并发</b>：实现必须线程安全；本工具本身是单线程 CLI，但接口不假设这一点。
 */
public interface MailRetentionStore {

    /**
     * 统计候选（到期时刻 &lt;= {@code cutoffMs}），并按状态拆分。
     *
     * @param cutoffMs 删除截止时刻
     * @param userId   只统计该用户；{@code null} = 全部用户
     */
    RetentionCounts countEligible(long cutoffMs, Long userId);

    /**
     * 取一批候选，按 {@code MailId} 升序。
     *
     * <p>升序是为了让归档文件里的行顺序稳定、可复核（同一份库重复导出，顺序一致）。
     *
     * @param cutoffMs 删除截止时刻
     * @param userId   只取该用户；{@code null} = 全部用户
     * @param limit    本批最多几条（&gt; 0）
     */
    List<Mail> scanEligible(long cutoffMs, Long userId, int limit);

    /**
     * 删除指定邮件中<b>仍满足到期条件</b>的行。
     *
     * <p><b>为什么按 {@code (UserId, MailId)} 而不是只按 {@code MailId}</b>：
     * {@code MailId} 只在用户内唯一（主键 {@code (UserId, MailId)}），
     * 只按它删会删到<b>别人的同号邮件</b>。
     *
     * @param cutoffMs 删除截止时刻（SQL 里再判一次，防止删掉不满足条件的行）
     * @param mails    刚才归档过的行；空列表直接返回 0
     * @return 实际删除行数（可能小于 {@code mails.size()}：有行被并发删掉了）
     */
    int deleteEligibleByMails(long cutoffMs, List<Mail> mails);

    /**
     * 按批删除候选（不归档时用）。
     *
     * @param cutoffMs 删除截止时刻
     * @param userId   只删该用户；{@code null} = 全部用户
     * @param limit    本批最多删几条（&gt; 0）
     * @return 实际删除行数（等于 {@code limit} 说明可能还有，调用方继续下一批）
     */
    int deleteEligibleBatch(long cutoffMs, Long userId, int limit);
}
