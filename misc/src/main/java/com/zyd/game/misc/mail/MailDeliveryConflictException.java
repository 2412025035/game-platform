package com.zyd.game.misc.mail;

/**
 * 同一个 {@code sourceCommandId} 被用于另一封内容不同的邮件。
 *
 * <p>重试必须复用原请求与原幂等键；换了标题、附件、收件人以外的内容却复用同一个键，
 * 说明调用方把两次业务意图混成了一次。此时既不能按重复投递返回成功，也不能插入第二封。
 */
public final class MailDeliveryConflictException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public MailDeliveryConflictException(String message) {
        super(message);
    }
}
