package com.zyd.game.rpc.match;

/**
 * 离开房间请求（{@code room.leave}）。
 *
 * @param requestId 调用方生成的幂等 id
 * @param roomId    目标房号
 * @param userId    玩家 id
 * @param leaseEpoch 调用方持有的房间租约代次
 */
public record RoomLeaveRequest(String requestId, String roomId, long userId, long leaseEpoch) {
}
