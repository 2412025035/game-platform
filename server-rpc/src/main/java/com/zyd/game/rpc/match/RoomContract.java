package com.zyd.game.rpc.match;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>跨服房间契约</b>：语义化的房间操作（建房 / 进房 / 离开 / 准备 / 再来一局 / 游戏命令）。
 *
 * <p><b>谁调用</b>：路径 A 由游戏服调用——匹配凑齐后收 {@code match.found} 并调 {@code room.create}
 * 建房（以 {@code matchId} 幂等）；玩家 {@code 2_1} 加入 / 重连时调 {@code room.enter}；
 * 客户端 {@code 2_2/2_3/2_4} 分别对应 {@code room.leave/ready/nextRound}；
 * 游戏内命令走 {@code room.gameCommand}（通用层不解析游戏命令语义）。
 * 路径 A（{@code room.enter{leaseEpoch}}）是唯一进房入口。
 *
 * <p>客户端命令字（{@code 2_*} / {@code 3_*}）不再原样透传给跨服：未来若做客户端直连跨服
 * 网关，作为独立网关项目重新设计进房鉴权，不在此契约里启用第二入口。
 */
@PeerContract("room")
public interface RoomContract {

    /**
     * 按匹配桌建房；同一 {@code matchId} 幂等（重复调用回同一个 {@code roomId}）。
     */
    RoomCreateReply create(RoomCreateRequest request);

    /** 进入 / 重连一个跨服房间；幂等（路径 A：游戏服代理，带 {@code leaseEpoch} 做切主校验）。 */
    RoomEnterReply enter(RoomEnterRequest request);

    /** 离开房间（对应客户端 {@code 2_2}）。 */
    RoomCommandReply leave(RoomLeaveRequest request);

    /** 准备 / 取消准备（对应客户端 {@code 2_3}）。 */
    RoomCommandReply ready(RoomReadyRequest request);

    /** 再来一局投票（对应客户端 {@code 2_4}）。 */
    RoomCommandReply nextRound(RoomNextRoundRequest request);

    /** 转发一条游戏内命令到房间的 {@code GameHandler}（通用层不解析 {@code gameCmd} / {@code payload}）。 */
    RoomCommandReply gameCommand(RoomGameCommandRequest request);
}
