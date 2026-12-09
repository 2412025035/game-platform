package com.zyd.game.rpc.usermail;

import java.util.Map;

import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * 邮件契约的线格式常量与编解码表。
 *
 * <p><b>为什么只写一处</b>：服务端注册与客户端调用都必须给出同一份「方法名 → codec」表；
 * 各写一份时，「少登记一个方法」的表现是运行期 {@code UNSUPPORTED}（看起来像对端没这个功能）。
 */
public final class MailDeliverCalls {

    /** 契约方法名（注册 codec 时的键，必须与 {@link MailDeliverContract#deliver} 一致）。 */
    public static final String METHOD_DELIVER = "deliver";

    /** 推导出的操作名（{@code @PeerContract("user.mail")} + 方法名）；线上契约不要改。 */
    public static final String OPERATION = "user.mail.deliver";

    private MailDeliverCalls() {
    }

    /** 方法名 → codec（服务端与客户端共用）。 */
    public static Map<String, PeerMethodCodec> codecs() {
        return Map.of(METHOD_DELIVER, new MailDeliverCodec());
    }
}
