package com.zyd.game.loginserver.channel;

import java.util.Optional;

/**
 * <b>仅用于测试与本地联调</b>的渠道校验器：把 token 直接当作第三方账号。
 *
 * <p><b>为什么它不能出现在生产装配里</b>：它接受任何 token，等于关闭鉴权。
 * 所以它放在 {@code src/test}（本文件所在树）而不是主代码，
 * 并且生产配置里根本没有「选择校验器」的开关 —— 没有配置真实的校验器就拒绝启动。
 *
 * <p>格式：{@code platform:channelId:thirdAccount}，例如 {@code sdk:0:openid-123}；
 * 不带 channelId 时用 0（测试渠道）。
 */
public final class PassthroughChannelVerifier implements ChannelVerifier {

    @Override
    public Optional<ChannelIdentity> verify(String platform, String token) {
        if (platform == null || platform.isBlank() || token == null || token.isBlank()) {
            return Optional.empty();
        }
        String[] parts = token.split(":", 3);
        if (parts.length == 3) {
            return Optional.of(new ChannelIdentity(platform, Integer.parseInt(parts[1]), parts[2]));
        }
        return Optional.of(new ChannelIdentity(platform, 0, token));
    }
}
