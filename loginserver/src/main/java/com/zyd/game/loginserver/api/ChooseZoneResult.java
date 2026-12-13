package com.zyd.game.loginserver.api;

/**
 * 选服结果：客户端拿 sessionId 连接 hostPort。
 * zoneId/zoneUnitId/hostPort 均来自用户所有者解析出的有效区服，可能是合服后的值。
 */
public record ChooseZoneResult(String sessionId, long userId, long accountId, int zoneId, int zoneUnitId,
                               String hostPort, boolean createdUser) {
}
