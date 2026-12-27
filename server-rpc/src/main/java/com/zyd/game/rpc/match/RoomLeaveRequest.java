package com.zyd.game.rpc.match;

/**
 * 离开房间请求（{@code room.leave}）。
 *
 * @param requestId 调用方生成的幂等 id
 * @param roomId    目标房号
 * @param userId    玩家 id
 */
public record RoomLeaveRequest(String requestId, String roomId, long userId) {
}
