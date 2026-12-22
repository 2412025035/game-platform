package com.zyd.game.rpc.match;

/**
 * 入队请求：一条匹配意图 + 调用方区服。
 *
 * @param requestId  调用方生成的幂等 id（同一意图重投用它去重）
 * @param userId     玩家 id
 * @param zoneId     所属游戏服区服（结果回告落点）
 * @param roomType   房型 id
 * @param rating     匹配评分
 * @param enqueuedAtMs 调用方时钟的入队时刻（ZSET score）
 */
public record MatchJoinRequest(String requestId, long userId, int zoneId,
                               String roomType, int rating, long enqueuedAtMs) {
}
