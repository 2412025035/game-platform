package com.zyd.game.rpc.match;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>跨服匹配契约</b>：{@code match.join} / {@code match.cancel}。
 *
 * <p><b>谁调用</b>：游戏服（mainserver）收到玩家的 {@code 2_5} / {@code 2_6} 命令后，
 * 经 {@code CrossServerRouterGateway} 把匹配意图送到跨服匹配 purpose。
 *
 * <p><b>队列与裁决在哪</b>：匹配队列在 Redis ZSET（多游戏服共享），
 * 凑桌裁决由 crossserver 的 {@code ddz-match} unit 串行执行。本契约只传意图与回执，
 * 不传房间实例 —— 房间结果由 {@code 2_103} 推送单独下发。
 *
 * <p><b>无状态</b>：同一 {@code requestId} 重投必须返回同一结论（幂等由队列 enqueue 保证）。
 */
@PeerContract("match")
public interface MatchContract {

    /** 入队一条匹配意图；服务端回执当前排队位置。 */
    MatchJoinReply join(MatchJoinRequest request);

    /** 取消一条匹配意图（幂等）。 */
    MatchCancelReply cancel(MatchCancelRequest request);
}
