package com.zyd.game.login.channel;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 渠道校验器的装配：<b>没有实现就拒绝启动</b>。
 *
 * <p><b>为什么不给一个默认放行实现</b>：默认放行等于「部署方忘了配」时网关对所有人开放，
 * 而现象是「登录都能过」—— 没有人会去查。这里宁可起不来，错误信息直接说该配什么。
 *
 * <p><b>生产实现从哪来</b>：第一版由部署方提供（各家渠道的 HTTP 验签），
 * 本模块只定端口与装配规则；测试用 {@code PassthroughChannelVerifier}（在 src/test）。
 */
@Configuration
public class ChannelVerifierConfig {

    /**
     * 兜底：没有任何 {@link ChannelVerifier} 实现时启动失败。
     *
     * <p>用一个「被调用即抛」的实现而不是直接抛在配置类里，
     * 是因为后者在 IDE 里表现为「类加载失败」，而前者把原因留到真正使用它的地方。
     */
    @Bean
    @ConditionalOnMissingBean(ChannelVerifier.class)
    public ChannelVerifier missingChannelVerifier() {
        return (platform, token) -> {
            throw new IllegalStateException(
                    "没有配置渠道校验器（ChannelVerifier）。登录网关不做「无鉴权」模式："
                            + "请提供一个 ChannelVerifier 实现（见 docs/login-gateway-plan.md §4.1）。");
        };
    }
}
