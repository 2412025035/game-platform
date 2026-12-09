package com.zyd.game.rpc.usermail;

/**
 * 邮件投递的结论。
 *
 * <p><b>三态而不是布尔</b>：把「已投递」「幂等命中」「被拒绝」压成一个 true/false，
 * 调用方就无法区分「第一次成功」与「重试命中」—— 而后者是<b>正常</b>结果，
 * 前者需要记录 `mailId` 做后续对账。
 *
 * @param delivered 是否本次真的写入了新邮件（{@code false} + {@code DUPLICATE} = 之前已投递）
 * @param mailId    新邮件的 {@code MailId}；未投递时为 0
 * @param reason    机器可读原因：{@code OK} / {@code DUPLICATE} / {@code REJECTED} /
 *                  {@code MAIL_DISABLED} / {@code BAD_REQUEST}
 */
public record MailDeliverReply(boolean delivered, long mailId, String reason) {

    public MailDeliverReply {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason 不能为空");
        }
    }

    public static MailDeliverReply delivered(long mailId) {
        return new MailDeliverReply(true, mailId, "OK");
    }

    public static MailDeliverReply duplicate() {
        return new MailDeliverReply(false, 0L, "DUPLICATE");
    }

    public static MailDeliverReply rejected(String reason) {
        return new MailDeliverReply(false, 0L, reason);
    }
}
