package com.zyd.game.misc.mail;

import java.util.List;
import java.util.Objects;

/**
 * <b>待写入的一封邮件</b>（还没有 {@code MailId}）。
 *
 * <p>与 {@link Mail} 分开的理由：{@code MailId} 是数据库分配的，而「发送前」的校验
 * （类型、过期时长、邮箱上限、附件上限）与「读出来之后」的判断不是一回事 ——
 * 用同一个类型会让「没有 id 的邮件」变成一堆 {@code mailId=0} 的假记录。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param userId      收件人
 * @param type        类型
 * @param title       标题
 * @param body        正文（{@code null} 视为空串）
 * @param attachments 附件（{@code null} 视为无）
 * @param operator    谁发的
 * @param reason      变更原因
 * @param createdAtMs 发送时刻
 * @param expireAtMs  过期时刻；必须晚于 {@code createdAtMs}
 */
public record MailDraft(long userId, MailType type, String title, String body,
                        List<MailAttachment> attachments, String operator, String reason,
                        long createdAtMs, long expireAtMs) {

    public MailDraft {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        Objects.requireNonNull(type, "type 不能为 null");
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("title 不能为空：没有标题的邮件在列表里无法辨认");
        }
        if (title.length() > Mail.MAX_TITLE_CHARS) {
            throw new IllegalArgumentException("title 超长：" + title.length() + " > " + Mail.MAX_TITLE_CHARS);
        }
        body = body == null ? "" : body;
        if (body.length() > Mail.MAX_BODY_CHARS) {
            throw new IllegalArgumentException("body 超长：" + body.length() + " > " + Mail.MAX_BODY_CHARS);
        }
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
        if (attachments.size() > Mail.MAX_ATTACHMENTS) {
            throw new IllegalArgumentException("附件项数超上限：" + attachments.size()
                    + " > " + Mail.MAX_ATTACHMENTS);
        }
        if (!type.allowsNoAttachments() && attachments.isEmpty()) {
            throw new IllegalArgumentException("类型 " + type + " 的邮件必须带附件"
                    + "（只有 SYSTEM 允许无附件：公告没有物品可领）");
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
     * 把这份草稿配上 id 变成可入库的 {@link Mail}。
     *
     * <p><b>id 从哪来</b>：{@code user_mail.MailId} 是「该用户邮箱内的序号」
     * （主键 {@code (UserId, MailId)}），正常投递时由投递器在 SQL 里分配
     * （{@code SELECT COALESCE(MAX(MailId),0)+1 ... WHERE UserId=?}），本方法只服务
     * 测试与特殊路径 —— 见 {@code game-platform/db/schema/20-user_z.schema.sql} 的头部注释。
     *
     * @param mailId 该用户邮箱内的序号（&gt; 0）
     */
    public Mail withId(long mailId) {
        return new Mail(mailId, userId, type, title, body, attachments, operator, reason,
                createdAtMs, expireAtMs, null, null, null);
    }
}
