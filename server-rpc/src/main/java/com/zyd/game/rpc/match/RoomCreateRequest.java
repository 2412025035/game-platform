package com.zyd.game.rpc.match;

/**
 * 建房请求：匹配凑齐一桌后由游戏服向 {@code ddz-room} 建房。
 *
 * <p><b>为什么带 {@code matchId}</b>：同一桌的每个玩家都会各自触发一次建房（各游戏服只知道自己
 * 收到的那条 {@code match.found} 通知），用 {@code matchId} 做幂等键，三次调用必然命中同一张桌：
 * 第一次真正建房，后两次拿回同一个 {@code roomId}。
 *
 * @param requestId   调用方生成的幂等 id
 * @param matchId     匹配单元分配的桌标识（幂等键）
 * @param roomType    房型 id（如 {@code doudizhu}）
 * @param ownerUserId 房主（匹配成员中按 userId 升序的第一个；只影响首座，不影响幂等）
 */
public record RoomCreateRequest(String requestId, String matchId, String roomType, long ownerUserId) {
}
