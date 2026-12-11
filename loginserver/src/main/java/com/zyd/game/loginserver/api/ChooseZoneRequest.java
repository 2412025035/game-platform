package com.zyd.game.loginserver.api;

/**
 * 选服（签发会话）的请求体。
 *
 * @param accountId  账号 id（由登录接口返回）
 * @param zoneId     目标区服
 * @param deviceInfo 设备信息（只记录）
 */
public record ChooseZoneRequest(long accountId, int zoneId, String deviceInfo) {
}
