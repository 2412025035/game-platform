package com.zyd.game.misc.mail.outbox;

import java.util.List;
import java.util.Optional;

import com.zyd.game.misc.mail.MailDraft;

/**
 * <b>GM 邮件 outbox（全局库 {@code platform_gm.user_mail_outbox}）的端口</b>。
 *
 * <h2>为什么需要 outbox，而不是 GM 直接写玩家库</h2>
 * 邮件是<b>玩家资产</b>，权威行必须落在玩家的分片库 {@code user_z<originZoneId>}。
 * 而 GM 是运营侧进程：它不应该持有全部玩家分片的连接与凭据（权限面随分片数量增长），
 * 也不应该把「玩家的库」当成自己的库。
 * 所以 GM 只写自己库里的 outbox（单行 INSERT，天然原子），由投递器
 * （{@code MailOutboxDeliverMain}）按 userId 路由到目标分片。
 *
 * <h2>状态机</h2>
 * <pre>
 * PENDING --投递成功--> DELIVERED
 * PENDING --投递失败（邮箱满 / 路由不存在 / 已过期）--> FAILED
 * DELIVERED --撤回--> WITHDRAWN（投递器把撤回同步到分片）
 * </pre>
 * <b>撤回只允许在 PENDING 阶段</b>：已投递的邮件在玩家库里，GM 单方面改 outbox
 * 只会造成「GM 显示已撤回、玩家还能看到」。投递器把 DELIVERED 且已撤回的行同步到分片后
 * 才标 WITHDRAWN。
 *
 * <p><b>并发</b>：实现必须线程安全；状态迁移用条件 UPDATE 闭合。
 */
public interface MailOutboxStore {

    /** 写一封待投递邮件（状态固定为 {@code PENDING}）。{@code outboxId} 由调用方生成。 */
    void insert(long outboxId, MailDraft draft);

    /** 按受理身份查（含投递状态）。 */
    Optional<OutboxMail> find(long outboxId);

    /** GM 视角的邮件列表（未撤回、未过期；已投递的仍显示）。 */
    List<OutboxMail> listVisible(long userId, long nowMs, int limit);

    /**
     * 撤回（<b>只对 {@code PENDING} 生效</b>）。
     *
     * @return {@code false} = 不存在 / 已投递 / 已撤回
     */
    boolean withdraw(long outboxId, long nowMs);

    /** 待投递的行（按创建时刻升序）。 */
    List<OutboxMail> pending(int limit);

    /** 已投递但之后被撤回的行（投递器要把撤回同步到分片）。 */
    List<OutboxMail> deliveredAndWithdrawn(int limit);

    /** 投递成功：{@code PENDING -> DELIVERED}。 */
    void markDelivered(long outboxId, long nowMs);

    /** 永久失败：{@code PENDING -> FAILED}（原因写进 {@code LastError}）。 */
    void markFailed(long outboxId, String error);

    /** 记一次失败尝试但保持 {@code PENDING}（可重试的瞬时错误）。 */
    void recordAttempt(long outboxId, String error);

    /** 撤回已同步到分片：{@code DELIVERED -> WITHDRAWN}。 */
    void markWithdrawn(long outboxId, long nowMs);
}
