package com.zyd.game.rpc.account;

/**
 * 账号解析请求：{@code account.resolveOrCreate}。
 *
 * <p><b>为什么没有 password / 渠道 token</b>：渠道鉴权发生在网关（它拿渠道 token 去验签），
 * 本契约只接收<b>已认证</b>的第三方账号身份。把渠道 token 传进游戏服等于让游戏服也实现一遍验签，
 * 两个地方都做就会漂移。
 *
 * <p><b>为什么必须带 {@code channelId}</b>：账号的渠道映射表主键是
 * {@code (ChannelId, ThirdAccount)}。只给平台名会查不到已有绑定，于是每次登录都新建账号。
 * {@code platform} 只用于日志与审计（人能读懂），{@code channelId} 才是存储的键。
 *
 * @param platform     平台标识（例如 {@code sdk} / {@code ckt}）
 * @param channelId    渠道数字 id（与渠道映射表的主键一致）
 * @param thirdAccount 渠道侧账号（openid / uid）；同一 channelId 内唯一
 */
public record AccountResolveRequest(String platform, int channelId, String thirdAccount) {

    /** {@code platform} 的 UTF-8 字节上限。 */
    public static final int MAX_PLATFORM_BYTES = 32;

    /** {@code thirdAccount} 的 UTF-8 字节上限。 */
    public static final int MAX_THIRD_ACCOUNT_BYTES = 128;
}
