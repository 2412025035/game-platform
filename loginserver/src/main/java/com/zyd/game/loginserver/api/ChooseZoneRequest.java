package com.zyd.game.loginserver.api;

/**
 * 选服请求。账号只从 loginTicket 解析，故意不声明 accountId：
 * 严格 JSON 会把额外 accountId 作为未知字段拒绝，避免客户端误以为它可以指定账号。
 * <p>{@code packageId} 必填（1–10 位不以 0 开头的数字），用于包体可见性校验。
 * <p>{@code clientAssetBuild} 是客户端外壳 buildId，用于登录期最低资源门槛（M2）。
 */
public record ChooseZoneRequest(String loginTicket, int zoneId, String deviceInfo, String os,
                                String clientVersion, String packageId, String clientAssetBuild) {
}