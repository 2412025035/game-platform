package com.zyd.game.loginserver.env;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.account.AccountService;
import com.zyd.game.loginserver.account.IdCardService;
import com.zyd.game.loginserver.account.PeerAccountService;
import com.zyd.game.loginserver.api.AuthIdCardController;
import com.zyd.game.loginserver.api.LoginController;
import com.zyd.game.loginserver.audit.AuditLog;
import com.zyd.game.loginserver.challenge.ChallengeService;
import com.zyd.game.loginserver.channel.ChannelVerifier;
import com.zyd.game.loginserver.channel.HttpChannelVerifier;
import com.zyd.game.loginserver.device.DeviceFingerprintService;
import com.zyd.game.loginserver.device.DeviceProfileRecorder;
import com.zyd.game.loginserver.device.RedisDeviceRegistry;
import com.zyd.game.loginserver.ip.IpRiskService;
import com.zyd.game.loginserver.location.SessionLocationWriter;
import com.zyd.game.loginserver.ratelimit.RateLimitService;
import com.zyd.game.loginserver.ratelimit.RateLimiter;
import com.zyd.game.loginserver.ratelimit.RedisSharedCounter;
import com.zyd.game.loginserver.risk.LoginAdmission;
import com.zyd.game.loginserver.risk.LoginDenyReader;
import com.zyd.game.loginserver.risk.LoginSignalPublisher;
import com.zyd.game.loginserver.session.IdCardTicketStore;
import com.zyd.game.loginserver.session.LoginTicketStore;
import com.zyd.game.loginserver.session.RedisSessionStore;
import com.zyd.game.loginserver.session.SessionStore;
import com.zyd.game.loginserver.session.SessionTokens;
import com.zyd.game.loginserver.trust.TrustStateService;
import com.zyd.game.loginserver.zone.CanaryRouter;
import com.zyd.game.loginserver.zone.ConfiguredZoneDirectory;
import com.zyd.game.loginserver.zone.PackageVisibility;
import com.zyd.game.loginserver.zone.ResourceZoneDirectory;
import com.zyd.game.loginserver.zone.ResourceZoneLoader;
import com.zyd.game.loginserver.zone.ZoneDirectory;
import com.zyd.game.misc.config.CommonConfigCache;
import com.zyd.game.misc.config.JdbcConfigRowSource;
import com.zyd.game.misc.config.PackageStateConfigCache;
import com.zyd.game.misc.key.RedisNames;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskEntitySignal;

import javax.sql.DataSource;
import java.time.Clock;

/**
 * 按环境组装整套运行时组件。
 *
 * <p>每个环境独立构建目录、会话 Redis、账号契约、渠道校验、风控/灰度/包体缓存与控制器；
 * 同一物理资源（如资源库）被多个环境引用时，各环境仍持有自己的连接查询与缓存实例。
 * 任一环境配置/连接/首次加载失败都抛异常，由组合根让进程启动失败。
 */
public final class LoginEnvironmentFactory {

    private static final int WEB_SESSION_TTL_SECONDS = 300;

    private final SessionRedisFactory redisFactory;
    private final Clock clock;

    public LoginEnvironmentFactory(SessionRedisFactory redisFactory, Clock clock) {
        this.redisFactory = redisFactory;
        this.clock = clock;
    }

    private static void validate(int envId, LoginProperties properties) {
        if (properties.session() == null || properties.session().ttlSeconds() <= 0) {
            throw new IllegalStateException("环境 " + envId + " 缺少配置 login.session.ttl-seconds（会话有效期，秒）");
        }
        LoginProperties.Redis redis = properties.redis();
        if (redis == null) {
            throw new IllegalStateException("环境 " + envId + " 缺少配置 login.redis（会话 Redis 节点）");
        }
        if (!RedisNames.SESSION.equals(redis.name())) {
            throw new IllegalStateException("环境 " + envId + " 的 login.redis.name 必须是 "
                    + RedisNames.SESSION + "（与游戏服同一节点），实际是 " + redis.name());
        }
        if (redis.host() == null || redis.host().isBlank() || redis.port() <= 0) {
            throw new IllegalStateException("环境 " + envId + " 的 login.redis.host / port 未配置：host="
                    + redis.host() + " port=" + redis.port());
        }
        if (redis.database() < 0) {
            throw new IllegalStateException("环境 " + envId + " 的 login.redis.database 不能为负："
                    + redis.database());
        }
        LoginProperties.Channel channel = properties.channel();
        if (channel == null || channel.platforms().isEmpty()) {
            throw new IllegalStateException("环境 " + envId + " 未配置渠道校验端点（login.channel.platforms）");
        }
        LoginProperties.Account account = properties.account();
        if (account == null || account.peer() == null || account.peer().isBlank()) {
            throw new IllegalStateException("环境 " + envId + " 未配置内部契约对端（login.account.peer）");
        }
        boolean resourceMode = properties.resource() != null && properties.resource().url() != null
                && !properties.resource().url().isBlank();
        if (!resourceMode && (properties.zones() == null || properties.zones().isEmpty())) {
            throw new IllegalStateException("环境 " + envId
                    + " 区服目录为空：请配置 login.resource.url 或至少一个 login.zones");
        }
    }

    private static DataSource dataSourceIfResourceMode(int envId, LoginProperties properties) {
        LoginProperties.Resource resource = properties.resource();
        if (resource == null || resource.url() == null || resource.url().isBlank()) {
            return null;
        }
        if (resource.driver() != null && !resource.driver().isBlank()) {
            try {
                Class.forName(resource.driver());
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException("环境 " + envId + " 的资源库 JDBC 驱动不存在："
                        + resource.driver(), e);
            }
        }
        return new DriverManagerDataSource(resource.url(), resource.user(), resource.password());
    }

    private static PeerAccountService buildPeer(int envId, LoginProperties.Account account) {
        String peer = account.peer().trim();
        int colon = peer.lastIndexOf(':');
        if (colon <= 0 || colon == peer.length() - 1) {
            throw new IllegalStateException("环境 " + envId + " 的 login.account.peer 必须是 host:port，实际："
                    + account.peer());
        }
        String host = peer.substring(0, colon).trim();
        int port;
        try {
            port = Integer.parseInt(peer.substring(colon + 1).trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException("环境 " + envId + " 的 login.account.peer 端口非法："
                    + account.peer());
        }
        return new PeerAccountService(host, port, account.deadlineMs(), account.token());
    }

    private static RateLimiter buildRateLimiter(LoginProperties properties, RedisNode redis) {
        LoginProperties.RateLimit rateLimit = properties.rateLimit();
        RateLimitService shared = null;
        if (rateLimit.sharedEnabled()) {
            shared = new RateLimitService(new RedisSharedCounter(redis), rateLimit.sharedWindowSeconds(),
                    rateLimit.sharedSoftLimit(), rateLimit.sharedHardLimit());
        }
        return new RateLimiter(rateLimit, System::nanoTime, shared);
    }

    public LoginEnvironment create(LoginProperties.Environment env, LoginProperties root) {
        int envId = env.id();
        LoginProperties properties = root.effectiveFor(env);
        validate(envId, properties);

        RedisNode redis = redisFactory.open(envId, properties.redis());
        ScheduledReloadScheduler configScheduler = null;
        try {
            SessionTokens tokens = new SessionTokens();
            DataSource dataSource = dataSourceIfResourceMode(envId, properties);
            ZoneDirectory zoneDirectory = buildZoneDirectory(properties, dataSource);
            PackageBuild packageBuild = buildPackageVisibility(envId, properties, dataSource);
            configScheduler = packageBuild.scheduler();
            PackageVisibility packageVisibility = packageBuild.visibility();

            CanaryRouter canary = new CanaryRouter(properties.canary());
            ChannelVerifier channelVerifier = new HttpChannelVerifier(properties.channel());
            PeerAccountService peer = buildPeer(envId, properties.account());
            AccountService accountService = peer;
            IdCardService idCardService = peer;
            AuditLog auditLog = new AuditLog(envId);
            com.zyd.game.loginserver.audit.GroupMetrics groupMetrics =
                    new com.zyd.game.loginserver.audit.GroupMetrics(clock,
                            com.zyd.game.loginserver.audit.GroupMetrics.DEFAULT_BUCKET_MILLIS,
                            com.zyd.game.loginserver.audit.GroupMetrics.DEFAULT_BUCKET_COUNT);

            LoginTicketStore loginTicketStore = new LoginTicketStore(redis, tokens, WEB_SESSION_TTL_SECONDS);
            IdCardTicketStore idCardTicketStore = new IdCardTicketStore(redis, tokens, WEB_SESSION_TTL_SECONDS);
            SessionStore sessionStore = new RedisSessionStore(redis, tokens, clock,
                    properties.session().ttlSeconds());
            SessionLocationWriter locationWriter = new SessionLocationWriter(redis);

            LoginProperties.Challenge challengeConfig = properties.challenge();
            ChallengeService challenge = new ChallengeService(redis, tokens, challengeConfig.difficultyBits(),
                    challengeConfig.ttlSeconds(), challengeConfig.passedTtlSeconds(),
                    challengeConfig.powDifficultyByClass());
            TrustStateService trust = new TrustStateService(redis, properties.trust().toPolicy());
            LoginDenyReader denyReader = new LoginDenyReader(redis);
            LoginAdmission admission = new LoginAdmission(redis, properties.risk().snapshotGroup());
            LoginSignalPublisher signalPublisher = new LoginSignalPublisher(redis, properties.product(),
                    RiskEntitySignal.DEFAULT_TTL_SECONDS);
            IpRiskService ipRisk = IpRiskService.load(properties.ipRisk().enabled(),
                    properties.ipRisk().rangesFile(), properties.ipRisk().levels(),
                    message -> org.slf4j.LoggerFactory.getLogger("login.ip-risk").warn("{}", message));
            RateLimiter rateLimiter = buildRateLimiter(properties, redis);
            DeviceProfileRecorder deviceRecorder = new DeviceProfileRecorder(
                    new DeviceFingerprintService(), new RedisDeviceRegistry(redis));

            LoginController loginController = new LoginController(channelVerifier, accountService,
                    zoneDirectory, sessionStore, loginTicketStore, idCardTicketStore, locationWriter,
                    properties, rateLimiter, auditLog, deviceRecorder, ipRisk, challenge, trust,
                    denyReader, signalPublisher, admission, canary, packageVisibility, groupMetrics);
            AuthIdCardController idCardController = new AuthIdCardController(idCardTicketStore,
                    idCardService, rateLimiter, auditLog, properties);

            final ScheduledReloadScheduler schedulerToClose = configScheduler;
            Runnable closeAction = () -> {
                if (schedulerToClose != null) {
                    schedulerToClose.shutdown();
                }
                try {
                    redis.close();
                } catch (RuntimeException e) {
                    org.slf4j.LoggerFactory.getLogger(getClass())
                            .warn("关闭环境 Redis 节点失败：env={}", envId, e);
                }
            };
            return new LoginEnvironment(envId, properties, redis, zoneDirectory, packageVisibility,
                    loginController, idCardController, groupMetrics, closeAction);
        } catch (RuntimeException e) {
            if (configScheduler != null) {
                configScheduler.shutdown();
            }
            try {
                redis.close();
            } catch (RuntimeException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            if (e instanceof IllegalStateException) {
                throw e;
            }
            throw new IllegalStateException("环境 " + envId + " 初始化失败：" + e.getMessage(), e);
        }
    }

    private ZoneDirectory buildZoneDirectory(LoginProperties properties, DataSource dataSource) {
        if (dataSource == null) {
            return new ConfiguredZoneDirectory(properties.zones());
        }
        long refreshMs = properties.resource().refreshMs() <= 0 ? 60_000L : properties.resource().refreshMs();
        ResourceZoneDirectory directory = ResourceZoneDirectory.of(new ResourceZoneLoader(dataSource),
                clock, refreshMs);
        // 启动期证明资源库可读且目录非空。
        directory.all();
        return directory;
    }

    private PackageBuild buildPackageVisibility(int envId, LoginProperties properties, DataSource dataSource) {
        if (dataSource == null) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn(
                    "环境 {} 未配置资源库：包体可见性过滤禁用（fail-open）", envId);
            return new PackageBuild(PackageVisibility.disabled(envId), null);
        }
        JdbcConfigRowSource rowSource = new JdbcConfigRowSource(new Jdbc(dataSource));
        CommonConfigCache commonConfig = new CommonConfigCache(rowSource);
        PackageStateConfigCache packageState = new PackageStateConfigCache(rowSource);
        long refreshSeconds = Math.max(1L, (properties.packageState().refreshMs() + 999L) / 1000L);
        ScheduledReloadScheduler scheduler = new ScheduledReloadScheduler(envId);
        try {
            // 初始加载失败直接拒绝启动；后续周期刷新失败由缓存保留旧快照。
            commonConfig.startReloadScheduler(scheduler, refreshSeconds);
            packageState.startReloadScheduler(scheduler, refreshSeconds);
        } catch (RuntimeException e) {
            scheduler.shutdown();
            throw new IllegalStateException("环境 " + envId + " 包状态/公共配置初始加载失败："
                    + e.getClass().getSimpleName(), e);
        }
        return new PackageBuild(new PackageVisibility(envId, commonConfig, packageState), scheduler);
    }

    private record PackageBuild(PackageVisibility visibility, ScheduledReloadScheduler scheduler) {
    }
}
