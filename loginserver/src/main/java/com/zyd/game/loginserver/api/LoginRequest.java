package com.zyd.game.loginserver.api;

/** 渠道登录请求；facilityId/os/clientVersion 目前只记录与限制长度，不参与区服准入。 */
public record LoginRequest(String platform, String token, String facilityId, String os, String clientVersion) {

    /** 与 {@code AccountResolveRequest.MAX_PLATFORM_BYTES} 保持一致，避免 RPC 编码期才失败。 */
    public static final int MAX_PLATFORM_BYTES = 32;
    public static final int MAX_TOKEN_BYTES = 4096;
}
