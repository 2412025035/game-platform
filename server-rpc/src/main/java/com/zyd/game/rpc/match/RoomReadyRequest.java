package com.zyd.game.rpc.match;

/**
 * 准备 / 取消准备请求（{@code room.ready}）。
 *
 * @param requestId 调用方生成的幂等 id
 * @param roomId    目标房号
 * @param userId    玩家 id
 */
public record RoomReadyRequest(String requestId, String roomId, long userId) {
}
