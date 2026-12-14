package com.zyd.game.rpc.userpay;

import java.util.Map;

import com.zyd.game.rpc.peer.contract.PeerContracts;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * 支付契约的操作名与编解码表（两侧共用同一份）。
 *
 * <p>{@link #OPERATION} 由 {@link PeerContracts#operationOf(Class, String)} 推导而不是手写：
 * 手写字符串拼错了仍然编译通过，而对端回 {@code UNSUPPORTED} —— 那看起来像「对方没部署这条操作」。
 */
public final class UserPayCalls {

    /** 契约方法名（注册 codec 时的键，必须与 {@link UserPayContract#deliver} 一致）。 */
    public static final String METHOD_DELIVER = "deliver";

    /** 操作名：{@code user.pay.deliver}。 */
    public static final String OPERATION = PeerContracts.operationOf(UserPayContract.class, METHOD_DELIVER);

    private UserPayCalls() {
    }

    /** 方法名 → codec（服务端与客户端共用）。 */
    public static Map<String, PeerMethodCodec> codecs() {
        return Map.of(METHOD_DELIVER, new PayDeliverCodec());
    }
}
