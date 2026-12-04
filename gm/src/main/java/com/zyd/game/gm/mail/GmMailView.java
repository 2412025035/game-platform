package com.zyd.game.gm.mail;

import java.util.List;
import java.util.Locale;

import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailType;
import com.zyd.game.misc.mail.outbox.OutboxMail;

/**
 * 邮件的对外视图（GM 页面与脚本用）。
 *
 * <p><b>为什么单独一个类型而不是直接把 {@link Mail} 序列化出去</b>：
 * {@code Mail} 是存储模型，字段随表结构走；视图是契约，字段随界面走。
 * 直接用存储模型当契约时，改一次表就等于悄悄改一次接口。
 *
 * @param mailId        邮件身份
 * @param userId        收件人
 * @param type          类型
 * @param title         标题
 * @param body          正文
 * @param attachments   附件
 * @param operator      发送人
 * @param reason        变更原因
 * @param createdAtMs   发送时刻
 * @param expireAtMs    过期时刻
 * @param readAtMs      已读时刻；{@code null} = 未读
 * @param claimedAtMs   领取时刻；{@code null} = 未领取
 * @param withdrawnAtMs 撤回时刻；{@code null} = 未撤回
 * @param deliveryStatus outbox 投递状态（{@code PENDING} / {@code DELIVERED} / {@code FAILED} /
 *                       {@code WITHDRAWN}）；{@code null} = 直接从玩家分片读到的行（没有 outbox 概念）
 */
public record GmMailView(long mailId, long userId, String type, String title, String body,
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

    /** 由存储模型转视图（{@code deliveryStatus} 为空：调用方没有 outbox 状态可给）。 */
    public static GmMailView of(Mail mail) {
        List<Attachment> attachments = mail.attachments().stream().map(Attachment::of).toList();
        return new GmMailView(mail.mailId(), mail.userId(), mail.type().name(), mail.title(),
                mail.body(), attachments, mail.operator(), mail.reason(), mail.createdAtMs(),
                mail.expireAtMs(), mail.readAtMs(), mail.claimedAtMs(), mail.withdrawnAtMs(), null);
    }

    /** 由 outbox 行转视图（带投递状态；已读 / 领取在玩家分片，outbox 不跟踪）。 */
    public static GmMailView of(OutboxMail outboxMail) {
        GmMailView view = of(outboxMail.mail());
        return new GmMailView(view.mailId(), view.userId(), view.type(), view.title(), view.body(),
                view.attachments(), view.operator(), view.reason(), view.createdAtMs(),
                view.expireAtMs(), view.readAtMs(), view.claimedAtMs(), view.withdrawnAtMs(),
                outboxMail.deliveryStatus());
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
