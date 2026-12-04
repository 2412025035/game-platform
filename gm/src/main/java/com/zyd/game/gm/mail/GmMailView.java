package com.zyd.game.gm.mail;

import java.util.List;
import java.util.Locale;

import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.misc.mail.outbox.OutboxMail;

/**
 * 邮件的对外视图（GM 页面与脚本用）。
 *
 * <p><b>为什么单独一个类型而不是直接把存储模型序列化出去</b>：
 * 存储模型字段随表结构走；视图是契约，字段随界面走。
 * 直接用存储模型当契约时，改一次表就等于悄悄改一次接口。
 *
 * <p><b>{@code outboxId} 不是玩家看到的 {@code mailId}</b>：GM 侧的身份是「受理行」
 * （{@code platform_gm.user_mail_outbox.OutboxId}）；玩家分片里的 {@code MailId}
 * 是「该用户邮箱内的序号」，投递时才分配。两者在 GM 页面上不应该混用。
 *
 * @param outboxId      受理行 id（GM 侧身份；撤回 / 查询都用它）
 * @param userId        收件人
 * @param type          类型
 * @param title         标题
 * @param body          正文
 * @param attachments   附件
 * @param operator      发送人
 * @param reason        变更原因
 * @param createdAtMs   发送时刻
 * @param expireAtMs    过期时刻
 * @param readAtMs      已读时刻；{@code null} = 未读（GM 侧不跟踪，恒为 null）
 * @param claimedAtMs   领取时刻；{@code null} = 未领取（GM 侧不跟踪，恒为 null）
 * @param withdrawnAtMs 撤回时刻；{@code null} = 未撤回
 * @param deliveryStatus outbox 投递状态（{@code PENDING} / {@code DELIVERED} / {@code FAILED} /
 *                       {@code WITHDRAWN}）
 */
public record GmMailView(long outboxId, long userId, String type, String title, String body,
                         List<Attachment> attachments, String operator, String reason,
                         long createdAtMs, long expireAtMs, Long readAtMs, Long claimedAtMs,
                         Long withdrawnAtMs, String deliveryStatus) {

    /**
     * 附件视图。
     *
     * @param type     物品种类
     * @param defineId 定义 id
     * @param amount   数量
     */
    public record Attachment(String type, int defineId, long amount) {

        static Attachment of(MailAttachment attachment) {
            return new Attachment(attachment.type(), attachment.defineId(), attachment.amount());
        }

        MailAttachment toDomain() {
            return new MailAttachment(type, defineId, amount);
        }
    }

    /** 由 outbox 行转视图（已读 / 领取在玩家分片，GM 侧不跟踪，恒为 {@code null}）。 */
    public static GmMailView of(OutboxMail row) {
        List<Attachment> attachments = row.attachments().stream().map(Attachment::of).toList();
        return new GmMailView(row.outboxId(), row.userId(), row.type().name(), row.title(), row.body(),
                attachments, row.operator(), row.reason(), row.createdAtMs(), row.expireAtMs(),
                null, null, row.withdrawnAtMs(), row.deliveryStatus());
    }

    /** 视图里的类型名 → 枚举；不认识时抛 {@link IllegalArgumentException}（带可选值）。 */
    static MailType parseType(String type) {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("type 不能为空（SYSTEM / ACTIVITY / COMPENSATION）");
        }
        try {
            return MailType.valueOf(type.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("不认识的邮件类型「" + type
                    + "」（可选：SYSTEM / ACTIVITY / COMPENSATION）", e);
        }
    }
}
