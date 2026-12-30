package com.zyd.game.loginserver.api;

/**
 * 区服列表请求；登录票是唯一身份凭据。
 *
 * @param loginTicket      登录票据
 * @param packageId        包 id（必填，1–10 位不以 0 开头的数字）
 * @param clientVersion    客户端版本（灰度分流与最低版本门槛；可空 = 无版本信息）
 * @param clientAssetBuild 客户端外壳 buildId（最低资源门槛；可空 = 不满足任何非空门槛）
 */
public record ZoneListRequest(String loginTicket, String packageId, String clientVersion,
                              String clientAssetBuild) {
}