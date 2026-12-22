package com.zyd.game.rpc.match;

/**
 * 取消匹配请求：定位队列成员所需的全部字段（用户、房型、评分桶）以及幂等 id。
 *
 * @param requestId    调用方生成的幂等 id
 * @param userId       玩家 id
 * @param roomType     房型 id
 * @param ratingBucket 评分桶（= rating / 300）
 */
public record MatchCancelRequest(String requestId, long userId, String roomType, int ratingBucket) {
}
