package com.zyd.game.loginserver.config;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.env.LoginEnvironment;
import com.zyd.game.loginserver.env.LoginEnvironmentRegistry;
import com.zyd.game.loginserver.zone.ZoneDirectory;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 就绪检查：按环境汇总会话 Redis 与区服目录可用性，不泄露地址/口令。
 *
 * <p>运行期单环境故障只标记该环境不可用，其他环境仍可服务：
 * 只要至少一个环境就绪，整体保持 UP 并在详情中列出故障环境；
 * 全部环境不可用才返回 OUT_OF_SERVICE。
 */
@Component
public class LoginReadinessHealthIndicator implements HealthIndicator {

    private final LoginEnvironmentRegistry registry;

    public LoginReadinessHealthIndicator(LoginEnvironmentRegistry registry) {
        this.registry = registry;
    }

    private static String check(LoginEnvironment env) {
        LoginProperties properties = env.properties();
        boolean channelConfigured = properties.channel() != null && !properties.channel().platforms().isEmpty();
        boolean peerConfigured = properties.account() != null && properties.account().peer() != null
                && !properties.account().peer().isBlank();
        boolean redisReady;
        try {
            env.sessionRedis().get("__login_health_check__");
            redisReady = true;
        } catch (RuntimeException e) {
            redisReady = false;
        }
        boolean directoryReady;
        try {
            ZoneDirectory zones = env.zoneDirectory();
            directoryReady = !zones.all().isEmpty();
            if (directoryReady && properties.resource() != null && properties.resource().url() != null
                    && !properties.resource().url().isBlank()) {
                for (LoginProperties.Zone zone : zones.all()) {
                    if (zones.route(zone.zoneId()).map(route -> !route.peerMissing()).orElse(false) == false) {
                        directoryReady = false;
                        break;
                    }
                }
                if (zones instanceof com.zyd.game.loginserver.zone.ResourceZoneDirectory resourceDirectory) {
                    directoryReady &= resourceDirectory.allRoutesHavePeers();
                }
            }
        } catch (RuntimeException e) {
            directoryReady = false;
        }
        if (channelConfigured && peerConfigured && redisReady && directoryReady) {
            return "UP";
        }
        List<String> reasons = new ArrayList<>();
        if (!channelConfigured) {
            reasons.add("channel_not_configured");
        }
        if (!peerConfigured) {
            reasons.add("account_peer_not_configured");
        }
        if (!redisReady) {
            reasons.add("redis_unavailable");
        }
        if (!directoryReady) {
            reasons.add("zone_directory_unavailable");
        }
        return String.join(",", reasons);
    }

    @Override
    public Health health() {
        List<LoginEnvironment> environments = registry.all();
        List<String> envDetails = new ArrayList<>(environments.size());
        boolean anyReady = false;
        boolean allReady = true;
        for (LoginEnvironment env : environments) {
            String status = check(env);
            envDetails.add("env." + env.id() + "=" + status);
            if ("UP".equals(status)) {
                anyReady = true;
            } else {
                allReady = false;
            }
        }
        Health.Builder builder = (anyReady || allReady) ? Health.up() : Health.outOfService();
        for (String detail : envDetails) {
            int eq = detail.indexOf('=');
            builder.withDetail(detail.substring(0, eq), detail.substring(eq + 1));
        }
        if (!allReady && anyReady) {
            builder.withDetail("degradedEnvs", "some environments unavailable");
        }
        return builder.build();
    }
}
