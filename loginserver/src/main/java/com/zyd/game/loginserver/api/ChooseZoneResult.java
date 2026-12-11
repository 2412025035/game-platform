package com.zyd.game.loginserver.api;

/**
 * 选服结果：客户端拿它去连游戏服。
 *
 * @param sessionId 会话凭证（不透明随机 token；交给游戏服的登录参数）
 * @param userId    用户 id
 * @param zoneId    有效区服（合服后可能不是请求的那个）
 * @param createUser 本次是否新建了角色
 */
public record ChooseZoneResult(String sessionId, long userId, int zoneId, boolean createUser) {
}
