package com.zyd.game.gm.mail;

import com.zyd.game.rpc.usermail.MailSendRequest;
import com.zyd.game.rpc.usermail.MailSendReply;

/** GM 到 mainserver 的邮件出口；超时/连接异常由实现抛 {@link GmMailSendUnknownException}。 */
public interface GmMailSendClient {

    MailSendReply send(MailSendRequest request);
}
