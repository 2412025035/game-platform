package com.zyd.game.rpc.match;

/**
 * 建房结果。
 *
 * @param created 是否本次新建（{@code false} = 同一 {@code matchId} 已经建过，返回既有房号）
 * @param roomId  分配 / 既有的房号；失败时为空串
 * @param reason  机器可读结果码（成功时为 {@code OK}）
 */
public record RoomCreateReply(boolean created, String roomId, String reason) {
}
