package com.zyd.game.rpc.match;

/**
 * 进入跨服房间的结果。
 *
 * @param joined     是否进房 / 重连成功
 * @param seat       座位号；失败时为 -1
 * @param resultCode 机器可读结果码（成功时为 {@code OK}；失败例如 {@code ROOM_FULL}）
 */
public record RoomEnterReply(boolean joined, int seat, String resultCode) {
}
