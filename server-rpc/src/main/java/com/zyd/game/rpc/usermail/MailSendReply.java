package com.zyd.game.rpc.usermail;

/** GM 直发结论：OK / DUPLICATE / SOURCE_CONFLICT / BAD_REQUEST / MAIL_DISABLED。 */
public record MailSendReply(boolean delivered, long mailId, String reason, String message) {

    public MailSendReply {
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason 不能为空");
        }
        message = message == null ? "" : message;
    }

    public static MailSendReply delivered(long mailId) {
        return new MailSendReply(true, mailId, "OK", "");
    }

    public static MailSendReply duplicate(long mailId) {
        return new MailSendReply(false, mailId, "DUPLICATE", "");
    }

    public static MailSendReply rejected(String reason, String message) {
        return new MailSendReply(false, 0L, reason, message);
    }
}
