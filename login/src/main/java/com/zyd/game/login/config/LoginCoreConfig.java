package com.zyd.game.login.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zyd.game.login.LoginProperties;
import com.zyd.game.login.session.SessionTokens;
import com.zyd.game.login.session.WebSessionStore;
import com.zyd.game.login.zone.ConfiguredZoneDirectory;
import com.zyd.game.login.zone.ZoneDirectory;
import com.zyd.game.redis.RedisNode;

/**
 * 区服目录与短时凭证的装配。
 *
 * <p>{@code webSessionId} 的有效期默认 5 分钟（规划 §4.4）：它只用于「刚登录」之后的
 * 实名 / 选服，太长等于多一个长期凭据。
 */
@Configuration
public class LoginCoreConfig {

    static final int WEB_SESSION_TTL_SECONDS = 300;

    @Bean
    public ZoneDirectory zoneDirectory(LoginProperties properties) {
        return new ConfiguredZoneDirectory(properties.zones());
    }

    @Bean
    public WebSessionStore webSessionStore(RedisNode sessionRedisNode, SessionTokens sessionTokens) {
        return new WebSessionStore(sessionRedisNode, sessionTokens, WEB_SESSION_TTL_SECONDS);
    }
}
