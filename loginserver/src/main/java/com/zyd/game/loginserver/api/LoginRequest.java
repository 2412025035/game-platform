package com.zyd.game.loginserver.api;

/**
 * 登录接口的请求体。
 *
 * <p><b>字段口径</b>：{@code platform} 与 {@code token} 是渠道鉴权的输入；
 * {@code os} / {@code clientVersion} 只记录，不参与判定。
 *
 * @param platform      平台标识（{@code sdk} / {@code ckt}）
 * @param token         渠道 token
 * @param os            客户端系统
 * @param clientVersion 客户端版本
 */
public record LoginRequest(String platform, String token, String os, String clientVersion) {
}
