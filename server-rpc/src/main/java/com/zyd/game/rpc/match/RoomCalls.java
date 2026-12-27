package com.zyd.game.rpc.match;

import java.util.Map;

import com.zyd.game.rpc.peer.contract.PeerContracts;
import com.zyd.game.rpc.peer.contract.PeerMethodCodec;

/**
 * 房间契约的操作名与编解码表（两侧共用同一份）。
 *
 * <p>{@link #OPERATION_ENTER} / {@link #OPERATION_CREATE} / {@link #OPERATION_ENTER_BY_TICKET} 由
 * {@link PeerContracts#operationOf(Class, String)} 推导而不是手写：
 * 手写字符串拼错了仍然编译通过，而对端回 {@code UNSUPPORTED}。
 *
 * <p><b>为什么房间与匹配分两个 purpose</b>：匹配是无状态裁决（进程可随时重启、队列在 Redis，
 * 进度不丢），房间是有状态承载（座位 / 手牌 / 计时器只在分片 actor 里）。分成两个 purpose 后
 * 两者可以各自承载、各自升级重启；同一个 purpose 会让「匹配功能升级」被迫重启全部在跑的对局。
 */
public final class RoomCalls {

    /** 跨服房间用途名（crossserver 的玩法模块与游戏服的调用方必须一致）。 */
    public static final String PURPOSE = "ddz-room";

    /** 契约方法名（注册 codec 时的键，必须与 {@link RoomContract#enter} 一致）。 */
    public static final String METHOD_ENTER = "enter";

    /** 契约方法名（注册 codec 时的键，必须与 {@link RoomContract#enterByTicket} 一致）。 */
    public static final String METHOD_ENTER_BY_TICKET = "enterByTicket";

    /** 契约方法名（注册 codec 时的键，必须与 {@link RoomContract#create} 一致）。 */
    public static final String METHOD_CREATE = "create";

    /** 契约方法名（注册 codec 时的键，必须与 {@link RoomContract#command} 一致）。 */
    public static final String METHOD_COMMAND = "command";

    /** 操作名：{@code room.enter}。 */
    public static final String OPERATION_ENTER = PeerContracts.operationOf(RoomContract.class, METHOD_ENTER);

    /** 操作名：{@code room.enterByTicket}。 */
    public static final String OPERATION_ENTER_BY_TICKET =
            PeerContracts.operationOf(RoomContract.class, METHOD_ENTER_BY_TICKET);

    /** 操作名：{@code room.create}。 */
    public static final String OPERATION_CREATE = PeerContracts.operationOf(RoomContract.class, METHOD_CREATE);

    /** 操作名：{@code room.command}。 */
    public static final String OPERATION_COMMAND = PeerContracts.operationOf(RoomContract.class, METHOD_COMMAND);

    private RoomCalls() {
    }

    /** 方法名 → codec（服务端与客户端共用）。 */
    public static Map<String, PeerMethodCodec> codecs() {
        return Map.of(METHOD_ENTER, new RoomEnterCodec(),
                METHOD_ENTER_BY_TICKET, new RoomTicketEnterCodec(),
                METHOD_CREATE, new RoomCreateCodec(),
                METHOD_COMMAND, new RoomCommandCodec());
    }
}
