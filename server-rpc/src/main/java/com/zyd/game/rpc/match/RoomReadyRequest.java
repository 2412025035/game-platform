package com.zyd.game.rpc.match;

/**
 * 准备 / 取消准备请求（{@code room.ready}）。
 *
 * @param requestId 调用方生成的幂等 id
 * @param roomId    目标房号
 * @param userId    玩家 id
 * @param leaseEpoch 调用方持有的房间租约代次
 */
public record RoomReadyRequest(String requestId, String roomId, long userId, long leaseEpoch) {
}
