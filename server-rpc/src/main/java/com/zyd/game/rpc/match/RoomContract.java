package com.zyd.game.rpc.match;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>跨服房间契约</b>：{@code room.create}、{@code room.enter}、{@code room.enterByTicket} 与
 * {@code room.command}。
 *
 * <p><b>谁调用</b>：路径 A 由游戏服调用——匹配凑齐后收 {@code match.found} 并调 {@code room.create}
 * 建房（以 {@code matchId} 幂等）；玩家 {@code 2_1} 加入 / 重连时调 {@code room.enter} 把座位意图
 * 送到 {@code ddz-room} unit。路径 B（一次票据）通过 {@code room.enterByTicket} 消费票据进房。
 * 房间实例只在跨服分片 actor 里，游戏服不碰房间状态。
 *
 * <p><b>为什么只有这几个方法</b>：进房之后的对局命令（出牌、叫分）走房间自己的 {@code 3_*}
 * 命令通道，本契约只负责「建房」与「把玩家放进座位 / 恢复重连」。
 */
@PeerContract("room")
public interface RoomContract {

    /**
     * 按匹配桌建房；同一 {@code matchId} 幂等（重复调用回同一个 {@code roomId}）。
     */
    RoomCreateReply create(RoomCreateRequest request);

    /** 进入 / 重连一个跨服房间；幂等（路径 A：游戏服代理，不消费票据）。 */
    RoomEnterReply enter(RoomEnterRequest request);

    /** 凭一次性房间票据进入跨服房间（消费 GETDEL，票内字段绑定 userId / roomId / leaseEpoch）。 */
    RoomTicketEnterReply enterByTicket(RoomTicketEnterRequest request);

    /** 转发一条房间内命令（{@code 2_2}/{@code 2_3}/{@code 2_4}/{@code 3_*}）到跨服房间单元。 */
    RoomCommandReply command(RoomCommandRequest request);
}
