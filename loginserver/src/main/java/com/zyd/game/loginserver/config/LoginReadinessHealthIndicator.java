package com.zyd.game.loginserver.config;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.zone.ResourceZoneDirectory;
import com.zyd.game.loginserver.zone.ZoneDirectory;
import com.zyd.game.redis.RedisNode;

/**
 * 就绪检查：报告配置与 Redis/目录是否可用，不连接游戏服，也不泄露地址/口令。
 * account peer 采用配置检查，避免 mainserver 尚未启动时网关整体退出。
 */
@Component
public class LoginReadinessHealthIndicator implements HealthIndicator {

    private final LoginProperties properties;
    private final RedisNode redis;
    private final ZoneDirectory zones;

    public LoginReadinessHealthIndicator(LoginProperties properties, RedisNode sessionRedisNode,
                                         ZoneDirectory zones) {
        this.properties = properties;
        this.redis = sessionRedisNode;
        this.zones = zones;
    }

    @Override
    public Health health() {
        boolean channelConfigured = properties.channel() != null && !properties.channel().platforms().isEmpty();
        boolean peerConfigured = properties.account() != null && properties.account().peer() != null
                && !properties.account().peer().isBlank();
        boolean redisReady;
        try {
            redis.get("__login_health_check__");
            redisReady = true;
        } catch (RuntimeException e) {
            redisReady = false;
        }
        boolean directoryReady;
        try {
            directoryReady = !zones.all().isEmpty();
            if (directoryReady && properties.resource() != null
                    && properties.resource().url() != null && !properties.resource().url().isBlank()) {
                // 资源库模式的 peer 是显式事实：缺 PeerHostPort 时不能靠默认账号节点猜 owner。
                for (LoginProperties.Zone zone : zones.all()) {
                    if (zones.route(zone.zoneId()).map(route -> !route.peerMissing()).orElse(false) == false) {
                        directoryReady = false;
                        break;
                    }
                }
                if (zones instanceof ResourceZoneDirectory resourceDirectory) {
                    directoryReady &= resourceDirectory.allRoutesHavePeers();
                }
            }
        } catch (RuntimeException e) {
            directoryReady = false;
        }
        if (channelConfigured && peerConfigured && redisReady && directoryReady) {
            return Health.up().build();
        }
        Health.Builder builder = Health.outOfService();
        if (!channelConfigured) {
            builder.withDetail("channel", "not_configured");
        }
        if (!peerConfigured) {
            builder.withDetail("accountPeer", "not_configured");
        }
        if (!redisReady) {
            builder.withDetail("redis", "unavailable");
        }
        if (!directoryReady) {
            builder.withDetail("zoneDirectory", "unavailable");
        }
        return builder.build();
    }
}
