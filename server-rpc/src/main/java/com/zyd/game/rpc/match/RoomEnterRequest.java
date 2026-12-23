package com.zyd.game.rpc.match;

/**
 * 进入跨服房间：玩家、来源游戏服、房号与房型。
 *
 * @param requestId 调用方生成的幂等 id
 * @param userId    玩家 id
 * @param zoneId    玩家所属游戏服区服（推送回源的落点）
 * @param roomId    目标房号
 * @param roomType  房型 id（如 {@code doudizhu}）
 */
public record RoomEnterRequest(String requestId, long userId, int zoneId, String roomId, String roomType) {
}
