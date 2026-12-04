package com.zyd.game.gameserver.ops.mail;

import com.zyd.game.misc.mail.outbox.OutboxMail;

/**
 * <b>投递器对玩家分片的最小能力</b>：路由、计数、按上限懒删除、按 outbox 行投递 / 撤回。
 *
 * <h2>为什么参数是 {@link OutboxMail} 而不是 {@code Mail}</h2>
 * 分片侧的 {@code MailId} 是「该用户邮箱内的序号」，<b>投递时才分配</b>
 * （按用户 {@code MAX(MailId)+1}）。投递器手里只有受理行（{@code OutboxId}），
 * 把它包装成一个带假 {@code MailId} 的 {@code Mail} 再让实现「忽略那个字段」，
 * 是这类工具最常见的静默错误来源。
 *
 * <h2>失败语义</h2>
 * <ul>
 *   <li>连不上 / SQL 失败：抛运行时异常，投递器按<b>可重试</b>处理（保持 PENDING）；</li>
 *   <li>{@code userId} 不是合法编码：抛 {@link UnroutableUserException}，
 *       投递器按<b>永久失败</b>处理 —— 重试一万次也解不出区号。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现必须线程安全（本工具当前单线程调用，但端口不该假定这一点）。
 */
interface MailShardGateway {

    /**
     * 解析投递目标（只读资源库，不建分片连接）。
     *
     * @throws UnroutableUserException {@code userId} 不是合法的十进制区号编码
     * @throws IllegalStateException   资源库里缺区服 / 逻辑库 / 物理库，或账号还是占位符
     */
    MailRoute routeOf(long userId);

    /** 该用户邮箱里的邮件总数（上限判据；含已领取、已撤回、已过期）。 */
    long countMails(long userId);

    /**
     * 该用户「可删」的邮件数：<b>附件已领取</b>（{@code ClaimedAtMs IS NOT NULL}）
     * 或<b>根本没有附件</b>。未领取的附件邮件永远不可删 —— 删了就是吞掉玩家还没拿到的东西。
     */
    long countDeletable(long userId);

    /**
     * 按上限腾地方：删最早的「可删」邮件，直到该用户邮件总数 &lt;= {@code limit}。
     *
     * <p><b>为什么是「删到 &lt;= limit」而不是「删到 &lt; limit」</b>：调用方在插入<b>之后</b>调用
     * （先插后删），所以插完再删到 limit 就正好是「上限 500」。
     *
     * <p><b>删不够就返回实际删掉的行数</b>，调用方照常保留新邮件：
     * 「全是未领取的附件邮件」时一封都不能删，总数超过上限也依旧保存。
     *
     * @param limit           每人邮件总数上限
     * @param excludeOutboxId 不为 {@code null} 时不动这一行（刚插进来的那封永远不该被删）
     * @return 实际删除行数
     */
    int pruneToLimit(long userId, int limit, Long excludeOutboxId);

    /**
     * 把一封受理行投递到分片：{@code MailId} 由实现按用户分配，{@code OutboxId} 原样写入。
     *
     * @return {@code true} = 本次插入；{@code false} = 该 {@code OutboxId} 已投递过
     *         （上一次投递成功但没来得及标 outbox —— 视为成功，不重复计）
     */
    boolean insertFromOutbox(OutboxMail row);

    /**
     * 撤回同步：条件 UPDATE（未领取 + 未撤回 + 属于该用户）。
     *
     * <p><b>按 {@code (UserId, OutboxId)} 定位</b>，不用 {@code MailId}：
     * 分片侧的 {@code MailId} 是投递时才分配的，outbox 里没有它。
     *
     * @return {@code false} = 玩家已领取 / 已撤回 / 行不存在（撤回已无意义，但仍算同步完成）
     */
    boolean withdrawByOutbox(long userId, long outboxId, long withdrawnAtMs);
}
