package com.zyd.game.misc.mail;

import java.util.List;
import java.util.Objects;

/**
 * <b>一封邮件</b>（玩家分片 {@code user_z<originZoneId>.user_mail} 的一行）的不可变视图。
 *
 * <h2>三个时间戳彼此独立，不要合并</h2>
 * <ul>
 *   <li>{@code readAtMs} —— 玩家<b>打开</b>过没有（界面上的未读小红点）；</li>
 *   <li>{@code claimedAtMs} —— 玩家<b>领取</b>过没有（能不能再领）；</li>
 *   <li>{@code withdrawnAtMs} —— GM <b>撤回</b>了没有（撤回后玩家看不到、也领不了）。</li>
 * </ul>
 * 「已读」不等于「已领取」（看过但没领是常态），「已领取」也不等于「已读」
 * （脚本直接领）。把它们合成一个状态列会让这三种问题互相冒充。
 *
 * <p><b>能不能领 = 三者全空 + 未过期</b>：{@link #claimableAt(long)} 是唯一判据，
 * 库里再用条件 UPDATE 兜一次（并发时只有一方成功）。
 *
 * <p><b>并发</b>：不可变记录。
 *
 * @param mailId        该用户邮箱内的序号（主键 {@code (UserId, MailId)}；不是全局 id）；
 *                      领取时的命令身份由它与 {@code userId} 一起派生（{@code mail:<userId>:<mailId>}）
 * @param userId        收件人
 * @param type          类型（决定可撤回性与默认过期）
 * @param title         标题（纯文本）
 * @param body          正文（纯文本，可为空串）
 * @param attachments   附件（可能为空 = 无附件）
 * @param operator      谁发的（GM 认证会话产生）
 * @param reason        变更原因（领取时写进流水）
 * @param createdAtMs   发送时刻
 * @param expireAtMs    过期时刻（过期即不可领，不自动补发）
 * @param readAtMs      已读时刻；{@code null} = 未读
 * @param claimedAtMs   领取时刻；{@code null} = 未领取
 * @param withdrawnAtMs 撤回时刻；{@code null} = 未撤回
 * @param persistedClaimCommandId 数据库保存的领取命令身份；{@code null} = 旧行，
 *                                按 {@code mail:<userId>:<mailId>} 回退
 */
public record Mail(long mailId, long userId, MailType type, String title, String body,
                   List<MailAttachment> attachments, String operator, String reason,
                   long createdAtMs, long expireAtMs, Long readAtMs, Long claimedAtMs,
                   Long withdrawnAtMs, String persistedClaimCommandId) {

    /** 旧构造入口：测试与尚未读取该列的调用方使用，领取命令身份按旧规则派生。 */
    public Mail(long mailId, long userId, MailType type, String title, String body,
                List<MailAttachment> attachments, String operator, String reason,
                long createdAtMs, long expireAtMs, Long readAtMs, Long claimedAtMs,
                Long withdrawnAtMs) {
        this(mailId, userId, type, title, body, attachments, operator, reason,
                createdAtMs, expireAtMs, readAtMs, claimedAtMs, withdrawnAtMs, null);
    }

    /** 标题的字符上限（与 DDL 的 {@code VARCHAR(64)} 对齐）。 */
    public static final int MAX_TITLE_CHARS = 64;

    /** 正文的字符上限（与 DDL 的 {@code VARCHAR(1024)} 对齐）。 */
    public static final int MAX_BODY_CHARS = 1024;

    /** 单封邮件的附件项上限（与协议层的 {@code MAX_ITEMS} 同一口径）。 */
    public static final int MAX_ATTACHMENTS = 100;

    public Mail {
        if (mailId == 0) {
            // 普通邮件为正；全服模板用 -BroadcastId 作为虚拟 id。0 不属于任何一侧。
            throw new IllegalArgumentException("mailId 不能为 0（普通邮件为正，广播为负）");
        }
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        Objects.requireNonNull(type, "type 不能为 null");
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("title 不能为空：没有标题的邮件在列表里无法辨认");
        }
        if (title.length() > MAX_TITLE_CHARS) {
            throw new IllegalArgumentException("title 超长：" + title.length() + " > " + MAX_TITLE_CHARS);
        }
        body = body == null ? "" : body;
        if (body.length() > MAX_BODY_CHARS) {
            throw new IllegalArgumentException("body 超长：" + body.length() + " > " + MAX_BODY_CHARS);
        }
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
        if (attachments.size() > MAX_ATTACHMENTS) {
            throw new IllegalArgumentException("附件项数超上限：" + attachments.size()
                    + " > " + MAX_ATTACHMENTS);
        }
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("operator 不能为空：没有发送人的邮件无法追责");
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason 不能为空：变更原因要进流水");
        }
        if (expireAtMs <= createdAtMs) {
            throw new IllegalArgumentException("expireAtMs 必须晚于 createdAtMs：createdAtMs="
                    + createdAtMs + " expireAtMs=" + expireAtMs);
        }
    }

    /**
     * 领取时使用的命令身份：{@code mail:<userId>:<mailId>}。
     *
     * <p><b>为什么必须带 userId</b>：{@code MailId} 是「该用户邮箱内的序号」
     * （主键 {@code (UserId, MailId)}），两个用户都会有 {@code mailId=1}。
     * 只写 {@code mail:<mailId>} 会让两个人的领取在 {@code user_item_command}（主键全局唯一）
     * 里撞成同一条命令 —— 后一个玩家会被判成「已经领过」，奖励静默不发。
     */
    public String claimCommandId() {
        return persistedClaimCommandId == null || persistedClaimCommandId.isBlank()
                ? MailIds.claimCommandId(userId, mailId)
                : persistedClaimCommandId;
    }

    /** 该邮件在 {@code nowMs} 时刻能否领取。 */
    public boolean claimableAt(long nowMs) {
        return claimedAtMs == null && withdrawnAtMs == null && nowMs < expireAtMs;
    }

    /** 是否已过期（与「能否领取」分开：过期邮件仍可被看到，只是不能领）。 */
    public boolean expiredAt(long nowMs) {
        return nowMs >= expireAtMs;
    }

    /** 是否已读。 */
    public boolean read() {
        return readAtMs != null;
    }

    /** 是否已领取。 */
    public boolean claimed() {
        return claimedAtMs != null;
    }

    /** 是否已撤回。 */
    public boolean withdrawn() {
        return withdrawnAtMs != null;
    }

    /** 该邮件当前能否被撤回（类型允许 + 未领取 + 未撤回）。 */
    public boolean withdrawable() {
        return type.withdrawable() && claimedAtMs == null && withdrawnAtMs == null;
    }
}
