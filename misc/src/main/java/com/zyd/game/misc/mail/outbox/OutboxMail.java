package com.zyd.game.misc.mail.outbox;

import java.util.List;

import com.zyd.game.misc.mail.MailAttachment;
import com.zyd.game.misc.mail.MailType;

/**
 * outbox 的一行：<b>受理身份 + 邮件内容 + 投递状态</b>。
 *
 * <h2>为什么这里没有 {@code MailId}</h2>
 * 分片侧的 {@code user_mail.MailId} 是「该用户邮箱内的序号」，只在投递时才分配
 * （按用户 {@code MAX+1}），GM 受理时还不存在。本记录装的是<b>受理行</b>：
 * {@code outboxId} 是 GM 侧 id 空间里的身份，投递后成为 {@code user_mail.OutboxId}。
 * 把两者混成一个字段，读代码的人就会以为「GM 发的 id 就是玩家看到的邮件号」。
 *
 * <p><b>并发</b>：不可变记录。
 *
 * @param outboxId      受理行 id（{@code platform_gm.user_mail_outbox.OutboxId}）
 * @param userId        收件人（路由键）
 * @param type          类型
 * @param title         标题
 * @param body          正文
 * @param attachments   附件（空 = 无附件）
 * @param operator      谁发的
 * @param reason        变更原因
 * @param createdAtMs   受理时刻
 * @param expireAtMs    过期时刻
 * @param withdrawnAtMs 撤回时刻；{@code null} = 未撤回
 * @param deliveryStatus {@code PENDING} / {@code DELIVERED} / {@code FAILED} / {@code WITHDRAWN}
 * @param attemptCount  已尝试投递次数
 * @param deliveredAtMs 投递成功时刻；{@code null} = 未投递
 * @param lastError     最近一次失败原因；{@code null} = 无
 */
public record OutboxMail(long outboxId, long userId, MailType type, String title, String body,
                         List<MailAttachment> attachments, String operator, String reason,
                         long createdAtMs, long expireAtMs, Long withdrawnAtMs,
                         String deliveryStatus, int attemptCount, Long deliveredAtMs, String lastError) {

    public OutboxMail {
        attachments = attachments == null ? List.of() : List.copyOf(attachments);
    }

    public boolean pending() {
        return "PENDING".equals(deliveryStatus);
    }

    public boolean delivered() {
        return "DELIVERED".equals(deliveryStatus);
    }

    /** 投递前是否已过期（{@code now >= ExpireAtMs}）。 */
    public boolean expiredAt(long nowMs) {
        return nowMs >= expireAtMs;
    }
}

