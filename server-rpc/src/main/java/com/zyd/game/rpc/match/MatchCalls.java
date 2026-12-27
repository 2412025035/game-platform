package com.zyd.game.rpc.match;

import java.util.Map;

import com.zyd.game.rpc.peer.contract.PeerContracts;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * 匹配契约的操作名与编解码表（两侧共用同一份）。
 *
 * <p>{@link #OPERATION_JOIN} / {@link #OPERATION_CANCEL} 由
 * {@link PeerContracts#operationOf(Class, String)} 推导而不是手写：
 * 手写字符串拼错了仍然编译通过，而对端回 {@code UNSUPPORTED}。
 */
public final class MatchCalls {

    /**
     * 跨服匹配用途名（crossserver 的玩法模块与游戏服的调用方必须一致）。
     *
     * <p>放在契约旁边而不是各写一份：两边拼错一个字的表现是游戏服把请求发到一个不存在的
     * purpose（{@code NOT_READY}），日志里看不出来是拼写问题。
     */
    public static final String PURPOSE = "ddz-match";

    /** 契约方法名（注册 codec 时的键，必须与 {@link MatchContract#join} 一致）。 */
    public static final String METHOD_JOIN = "join";

    /** 契约方法名（注册 codec 时的键，必须与 {@link MatchContract#cancel} 一致）。 */
    public static final String METHOD_CANCEL = "cancel";

    /** 操作名：{@code match.join}。 */
    public static final String OPERATION_JOIN = PeerContracts.operationOf(MatchContract.class, METHOD_JOIN);

    /** 操作名：{@code match.cancel}。 */
    public static final String OPERATION_CANCEL = PeerContracts.operationOf(MatchContract.class, METHOD_CANCEL);

    /**
     * 匹配结果通知的通道 C 事件名（跨服 {@code ddz-match} → 成员所在游戏服）。
     *
     * <p>载荷是 {@link MatchFoundNotice} 的二进制（{@link MatchFoundCodec}），不是 {@code 2_103}：
     * 房号要由 {@code ddz-room} 分配，游戏服收到通知后先 {@code room.create} 再给玩家推 {@code 2_103}。
     */
    public static final String MATCH_FOUND_EVENT = "match.found";

    /** {@code 2_103.linkMode}：链路 A（经游戏服转发；当前唯一实现的模式）。 */
    public static final String LINK_MODE_GATEWAY = "A";

    private MatchCalls() {
    }

    /** 方法名 → codec（服务端与客户端共用）。 */
    public static Map<String, PeerMethodCodec> codecs() {
        return Map.of(
                METHOD_JOIN, new MatchJoinCodec(),
                METHOD_CANCEL, new MatchCancelCodec());
    }
}
