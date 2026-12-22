package com.zyd.game.loginserver.api;

/** 区服列表请求；登录票是唯一身份凭据。{@code clientVersion} 用于灰度分流（可空 = 按账号百分比）。 */
public record ZoneListRequest(String loginTicket, String packageId, String clientVersion) {

    /** 兼容旧客户端：不带版本时只按账号百分比分组。 */
    public ZoneListRequest(String loginTicket, String packageId) {
        this(loginTicket, packageId, null);
    }
}
