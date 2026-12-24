package com.zyd.game.rpc.settlement;

import java.util.Map;

import com.zyd.game.rpc.peer.contract.PeerContracts;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * 结算契约的操作名与编解码表（两侧共用同一份）。
 *
 * <p>{@link #OPERATION_APPLY} 由 {@link PeerContracts#operationOf(Class, String)} 推导而不是手写：
 * 手写字符串拼错了仍然编译通过，而对端只会回 {@code UNSUPPORTED}。
 */
public final class SettlementCalls {

    /** 契约方法名（注册 codec 时的键，必须与 {@link SettlementContract#apply} 一致）。 */
    public static final String METHOD_APPLY = "apply";

    /** 操作名：{@code user.settlement.apply}。 */
    public static final String OPERATION_APPLY = PeerContracts.operationOf(SettlementContract.class, METHOD_APPLY);

    private SettlementCalls() {
    }

    /** 方法名 → codec（服务端与客户端共用）。 */
    public static Map<String, PeerMethodCodec> codecs() {
        return Map.of(METHOD_APPLY, new SettlementApplyCodec());
    }
}
