package com.zyd.game.rpc.match;

/**
 * 再来一局投票请求（{@code room.nextRound}）。
 *
 * @param requestId 调用方生成的幂等 id
 * @param roomId    目标房号
 * @param userId    玩家 id
 */
public record RoomNextRoundRequest(String requestId, String roomId, long userId) {
}
