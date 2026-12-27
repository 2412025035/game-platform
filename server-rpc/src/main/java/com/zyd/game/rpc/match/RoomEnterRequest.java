package com.zyd.game.rpc.match;

/**
 * 进入跨服房间：玩家、来源游戏服、房号与请求方看到的租约代次。
 *
 * <p><b>不含 {@code roomType}</b>：房间在跨服建房时已经确定房型，进房按 {@code roomId}
 * 定位房间后使用房间自身的 {@code RoomType}，调用方无需（也不应）再传一份。
 *
 * @param requestId  调用方生成的幂等 id
 * @param userId     玩家 id
 * @param zoneId     玩家所属游戏服区服（推送回源的落点）
 * @param roomId     目标房号
 * @param leaseEpoch 请求方路由表里房间所在组的 {@code ownerEpoch}；{@code 0} = 不校验（单测）。
 *                   与房间单元当前代次不一致时回 {@code NOT_OWNER}，调用方据此刷新路由。
 */
public record RoomEnterRequest(String requestId, long userId, int zoneId, String roomId, long leaseEpoch) {
}
