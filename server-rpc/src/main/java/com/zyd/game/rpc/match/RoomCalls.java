package com.zyd.game.rpc.match;

import java.util.Map;

import com.zyd.game.rpc.peer.contract.PeerContracts;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * 房间契约的操作名与编解码表（两侧共用同一份）。
 *
 * <p>{@link #OPERATION_ENTER} 由 {@link PeerContracts#operationOf(Class, String)} 推导而不是手写：
 * 手写字符串拼错了仍然编译通过，而对端回 {@code UNSUPPORTED}。
 */
public final class RoomCalls {

    /**
     * 跨服房间用途名（crossserver 的玩法模块与游戏服的调用方必须一致）。
     *
     * <p>与匹配共用同一个 purpose：房间与匹配都是斗地主跨服玩法的一部分，分成两个 purpose
     * 会让「匹配到桌 → 进房」跨两次路由解析。
     */
    public static final String PURPOSE = MatchCalls.PURPOSE;

    /** 契约方法名（注册 codec 时的键，必须与 {@link RoomContract#enter} 一致）。 */
    public static final String METHOD_ENTER = "enter";

    /** 操作名：{@code room.enter}。 */
    public static final String OPERATION_ENTER = PeerContracts.operationOf(RoomContract.class, METHOD_ENTER);

    private RoomCalls() {
    }

    /** 方法名 → codec（服务端与客户端共用）。 */
    public static Map<String, PeerMethodCodec> codecs() {
        return Map.of(METHOD_ENTER, new RoomEnterCodec());
    }
}
