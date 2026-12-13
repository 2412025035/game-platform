package com.zyd.game.rpc.usermail;

import java.util.Map;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/** GM 直发契约的操作名与 codec 表。 */
public final class MailSendCalls {

    public static final String METHOD_SEND = "send";
    public static final String OPERATION = "user.mail.send";

    private MailSendCalls() {
    }

    public static Map<String, PeerMethodCodec> codecs() {
        return Map.of(METHOD_SEND, new MailSendCodec());
    }
}
