package com.zyd.game.loginserver.channel;

/**
 * 渠道鉴权的结论：一个<b>已认证的第三方账号</b>。
 *
 * @param platform     平台标识（例如 {@code sdk} / {@code ckt}）；只用于日志与审计
 * @param channelId    渠道数字 id：账号表与渠道映射表的主键成分，不能省
 * @param thirdAccount 渠道侧账号（openid / uid）
 */
public record ChannelIdentity(String platform, int channelId, String thirdAccount) {

    public ChannelIdentity {
        if (platform == null || platform.isBlank()) {
            throw new IllegalArgumentException("platform 不能为空");
        }
        if (channelId < 0) {
            throw new IllegalArgumentException("channelId 不能为负：" + channelId);
        }
        if (thirdAccount == null || thirdAccount.isBlank()) {
            throw new IllegalArgumentException("thirdAccount 不能为空");
        }
    }
}
