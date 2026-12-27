package com.zyd.game.rpc.match;

/**
 * 进入跨服房间：玩家、来源游戏服、房号、房型与请求方看到的租约代次。
 *
 * @param requestId  调用方生成的幂等 id
 * @param userId     玩家 id
 * @param zoneId     玩家所属游戏服区服（推送回源的落点）
 * @param roomId     目标房号
 * @param roomType   房型 id（如 {@code doudizhu}）
 * @param leaseEpoch 请求方路由表里房间所在组的 {@code ownerEpoch}；{@code 0} = 不校验（旧调用方 / 单测）。
 *                   与房间单元当前代次不一致时回 {@code NOT_OWNER}，调用方据此刷新路由。
 */
public record RoomEnterRequest(String requestId, long userId, int zoneId, String roomId, String roomType,
                               long leaseEpoch) {

    /** 兼容旧线格式：不带代次（等价于 {@code leaseEpoch=0}，不做代次校验）。 */
    public RoomEnterRequest(String requestId, long userId, int zoneId, String roomId, String roomType) {
        this(requestId, userId, zoneId, roomId, roomType, 0L);
    }
}
