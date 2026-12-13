package com.zyd.game.loginserver.api;

/** 区服列表请求；登录票是唯一身份凭据。 */
public record ZoneListRequest(String loginTicket, String packageId) {
}
