package com.zyd.game.gm.mail;

/** RPC 超时/断连/对端执行失败：邮件可能已经写入，不能换 requestKey 重发。 */
public final class GmMailSendUnknownException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public GmMailSendUnknownException(String message, Throwable cause) {
        super(message, cause);
    }
}
