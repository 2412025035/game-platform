package com.zyd.game.loginserver.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.session.IdCardTicketStore;
import com.zyd.game.loginserver.session.LoginTicketStore;
import com.zyd.game.loginserver.session.SessionTokens;
import com.zyd.game.loginserver.zone.ConfiguredZoneDirectory;
import com.zyd.game.loginserver.zone.ResourceZoneDirectory;
import com.zyd.game.loginserver.zone.ResourceZoneLoader;
import com.zyd.game.loginserver.zone.ZoneDirectory;
import com.zyd.game.redis.RedisNode;

/**
 * 区服目录与短时凭证的装配。
 *
 * <p>登录票与实名票的有效期默认 5 分钟（规划 §4）：只用于「刚登录」之后的选服 / 实名，
 * 太长等于多一个长期凭据。
 */
@Configuration
public class LoginCoreConfig {

    static final int WEB_SESSION_TTL_SECONDS = 300;

    @Bean
    public ZoneDirectory zoneDirectory(LoginProperties properties, java.time.Clock clock) {
        LoginProperties.Resource resource = properties.resource();
        if (resource == null || resource.url() == null || resource.url().isBlank()) {
            // 未配资源库：用配置化目录（部署方显式给出的静态清单）；空清单是部署错误。
            if (properties.zones() == null || properties.zones().isEmpty()) {
                throw new IllegalStateException("区服目录为空：请配置 login.resource.url 或至少一个 login.zones");
            }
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
        ResourceZoneDirectory directory = ResourceZoneDirectory.of(new ResourceZoneLoader(dataSource), clock,
                refreshMs);
        // 启动期就证明资源库可读且目录非空；首次失败不接收流量。
        directory.all();
        return directory;
    }

    @Bean
    public com.zyd.game.loginserver.zone.CanaryRouter canaryRouter(LoginProperties properties) {
        return new com.zyd.game.loginserver.zone.CanaryRouter(properties.canary());
    }

    @Bean
    public LoginTicketStore loginTicketStore(RedisNode sessionRedisNode, SessionTokens sessionTokens) {
        return new LoginTicketStore(sessionRedisNode, sessionTokens, WEB_SESSION_TTL_SECONDS);
    }

    @Bean
    public IdCardTicketStore idCardTicketStore(RedisNode sessionRedisNode, SessionTokens sessionTokens) {
        return new IdCardTicketStore(sessionRedisNode, sessionTokens, WEB_SESSION_TTL_SECONDS);
    }

    @Bean
    public com.zyd.game.loginserver.challenge.ChallengeService challengeService(
            LoginProperties properties,
            @org.springframework.beans.factory.annotation.Qualifier("sessionRedisNode") RedisNode sessionRedisNode,
            SessionTokens sessionTokens) {
        LoginProperties.Challenge config = properties.challenge();
        return new com.zyd.game.loginserver.challenge.ChallengeService(sessionRedisNode, sessionTokens,
                config.difficultyBits(), config.ttlSeconds(), config.passedTtlSeconds(),
                config.powDifficultyByClass());
    }

    @Bean
    public com.zyd.game.loginserver.trust.TrustStateService trustStateService(
            LoginProperties properties,
            @org.springframework.beans.factory.annotation.Qualifier("sessionRedisNode") RedisNode sessionRedisNode) {
        return new com.zyd.game.loginserver.trust.TrustStateService(sessionRedisNode,
                properties.trust().toPolicy());
    }

    /**
     * 登录拒绝读取器：读 GM 审核台写在会话 Redis 上的镜像（{@code rs:deny:*}）。
     *
     * <p>与限流计数同一处 Redis：登录网关已经依赖它，不引入第二个存储。
     * 读失败在 {@link LoginDenyReader} 内 fail-open。
     */
    @Bean
    public com.zyd.game.loginserver.risk.LoginDenyReader loginDenyReader(
            @org.springframework.beans.factory.annotation.Qualifier("sessionRedisNode")
            RedisNode sessionRedisNode) {
        return new com.zyd.game.loginserver.risk.LoginDenyReader(sessionRedisNode);
    }

    /**
     * 登录准入：读一次档位快照与拒绝镜像，决定放行 / 要求验证 / 拒绝。
     *
     * <p>读失败按「提高验证等级」处理（冒一次人机校验），不放行无验证的新会话；
     * 语义见 {@link com.zyd.game.loginserver.risk.LoginAdmission}。
     *
     * @param snapshotGroup 快照分组，必须与游戏服 {@code risk:snapshot:{group}} 的轮询组一致
     */
    @Bean
    public com.zyd.game.loginserver.risk.LoginAdmission loginAdmission(
            @org.springframework.beans.factory.annotation.Qualifier("sessionRedisNode")
            RedisNode sessionRedisNode,
            @org.springframework.beans.factory.annotation.Value("${login.risk.snapshot-group:default}")
            String snapshotGroup) {
        return new com.zyd.game.loginserver.risk.LoginAdmission(sessionRedisNode, snapshotGroup);
    }

    /**
     * 登录服信号发布器（来源 {@code ls}）：把登录期证据写进会话 Redis，决策面按来源合并读取。
     *
     * <p>fail-open：写入失败只记 WARN，不影响登录（见 {@link com.zyd.game.loginserver.risk.LoginSignalPublisher}）。
     */
    @Bean
    public com.zyd.game.loginserver.risk.LoginSignalPublisher loginSignalPublisher(
            LoginProperties properties,
            @org.springframework.beans.factory.annotation.Qualifier("sessionRedisNode")
            RedisNode sessionRedisNode) {
        return new com.zyd.game.loginserver.risk.LoginSignalPublisher(sessionRedisNode,
                properties.product(), com.zyd.game.risk.RiskEntitySignal.DEFAULT_TTL_SECONDS);
    }

    /**
     * 客户端上报的受理入口：时间戳可信度（手机默认 10 分钟偏差）+ {@code reportId} 去重。
     *
     * <p>偏差来自 {@code LoginProperties.mobile()}；去重窗口 10 分钟（设计文档 §7.3）。
     * 两者都 fail-open，绝不参与安全决策。
     */
    @Bean
    public com.zyd.game.loginserver.risk.ClientReportIntake clientReportIntake(
            LoginProperties properties,
            @org.springframework.beans.factory.annotation.Qualifier("sessionRedisNode")
            RedisNode sessionRedisNode) {
        com.zyd.game.risk.ClientReportValidator validator =
                new com.zyd.game.risk.ClientReportValidator(properties.mobile().maxClockSkewMs());
        com.zyd.game.loginserver.risk.ClientReportDeduper deduper =
                new com.zyd.game.loginserver.risk.ClientReportDeduper(sessionRedisNode, properties.product());
        return new com.zyd.game.loginserver.risk.ClientReportIntake(validator, deduper);
    }

    @Bean
    public com.zyd.game.loginserver.ip.IpRiskService ipRiskService(LoginProperties properties) {
        LoginProperties.IpRisk config = properties.ipRisk();
        return com.zyd.game.loginserver.ip.IpRiskService.load(config.enabled(), config.rangesFile(),
                config.levels(),
                message -> org.slf4j.LoggerFactory.getLogger("login.ip-risk").warn("{}", message));
    }

    @Bean
    public com.zyd.game.loginserver.ratelimit.RateLimiter rateLimiter(
            LoginProperties properties,
            @org.springframework.beans.factory.annotation.Qualifier("sessionRedisNode")
            RedisNode sessionRedisNode) {
        LoginProperties.RateLimit rateLimit = properties.rateLimit();
        com.zyd.game.loginserver.ratelimit.RateLimitService shared = null;
        if (rateLimit.sharedEnabled()) {
            // 共享计数复用会话 Redis：登录网关已经依赖它，不引入第二个存储。
            shared = new com.zyd.game.loginserver.ratelimit.RateLimitService(
                    new com.zyd.game.loginserver.ratelimit.RedisSharedCounter(sessionRedisNode),
                    rateLimit.sharedWindowSeconds(), rateLimit.sharedSoftLimit(), rateLimit.sharedHardLimit());
        }
        return new com.zyd.game.loginserver.ratelimit.RateLimiter(rateLimit, System::nanoTime, shared);
    }

    @Bean
    public com.zyd.game.loginserver.audit.AuditLog auditLog() {
        return new com.zyd.game.loginserver.audit.AuditLog();
    }

    /**
     * 设备档案记录器：指纹是纯计算，档案写会话 Redis（与限流计数同一处，多实例共享）。
     * 登录入口对它 fail-open：存储抖动只影响分析，不影响登录。
     */
    @Bean
    public com.zyd.game.loginserver.device.DeviceProfileRecorder deviceProfileRecorder(
            @org.springframework.beans.factory.annotation.Qualifier("sessionRedisNode")
            RedisNode sessionRedisNode) {
        return new com.zyd.game.loginserver.device.DeviceProfileRecorder(
                new com.zyd.game.loginserver.device.DeviceFingerprintService(),
                new com.zyd.game.loginserver.device.RedisDeviceRegistry(sessionRedisNode));
    }
}
