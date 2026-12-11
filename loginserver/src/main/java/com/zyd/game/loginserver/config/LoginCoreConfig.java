package com.zyd.game.loginserver.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.session.SessionTokens;
import com.zyd.game.loginserver.session.WebSessionStore;
import com.zyd.game.loginserver.zone.ConfiguredZoneDirectory;
import com.zyd.game.loginserver.zone.ResourceZoneDirectory;
import com.zyd.game.loginserver.zone.ResourceZoneLoader;
import com.zyd.game.loginserver.zone.ZoneDirectory;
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
    public ZoneDirectory zoneDirectory(LoginProperties properties, java.time.Clock clock) {
        LoginProperties.Resource resource = properties.resource();
        if (resource == null || resource.url() == null || resource.url().isBlank()) {
            // 未配资源库：用配置化目录（部署方显式给出的静态清单）。
            return new ConfiguredZoneDirectory(properties.zones());
        }
        if (resource.driver() != null && !resource.driver().isBlank()) {
            try {
                Class.forName(resource.driver());
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("区服目录的 JDBC 驱动不存在：" + resource.driver(), e);
            }
        }
        javax.sql.DataSource dataSource = new com.zyd.game.jdbc.DriverManagerDataSource(
                resource.url(), resource.user(), resource.password());
        long refreshMs = resource.refreshMs() <= 0 ? 60_000L : resource.refreshMs();
        return ResourceZoneDirectory.of(new ResourceZoneLoader(dataSource), clock, refreshMs);
    }

    @Bean
    public WebSessionStore webSessionStore(RedisNode sessionRedisNode, SessionTokens sessionTokens) {
        return new WebSessionStore(sessionRedisNode, sessionTokens, WEB_SESSION_TTL_SECONDS);
    }

    @Bean
    public com.zyd.game.loginserver.ratelimit.RateLimiter rateLimiter(LoginProperties properties) {
        return new com.zyd.game.loginserver.ratelimit.RateLimiter(properties.rateLimit(), System::nanoTime);
    }

    @Bean
    public com.zyd.game.loginserver.audit.AuditLog auditLog() {
        return new com.zyd.game.loginserver.audit.AuditLog();
    }
}
