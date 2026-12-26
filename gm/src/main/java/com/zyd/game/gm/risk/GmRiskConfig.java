package com.zyd.game.gm.risk;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.redis.RedisManager;
import com.zyd.game.redis.RedisNodeSpec;
import com.zyd.game.risk.RiskPolicy;
import com.zyd.game.risk.RiskPolicyCodec;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 风控审核台的装配。
 *
 * <p><b>复用审计库连接池</b>：审核表与审计日志同在 {@code platform_gm}，一个 GM 进程
 * 不需要第二个池（池由 {@code GmAuditConfig} 创建并负责关闭）。
 *
 * <p><b>镜像 Redis 是可选的</b>：配了 {@code gm.risk.deny-mirror.host} 才建节点；
 * 没配时拒绝登录仍会写库，但下发会明确失败（{@code DENY_MIRROR_NOT_CONFIGURED}），
 * 不会假装已经生效。
 *
 * <p><b>默认关闭</b>：{@code gm.risk.enabled=false} 时本装配不创建任何 bean，接口 404。
 */
@Configuration
@EnableConfigurationProperties(GmRiskProperties.class)
@ConditionalOnProperty(name = "gm.risk.enabled", havingValue = "true")
public class GmRiskConfig {

    /**
     * 镜像 Redis 在 {@link RedisManager} 里的节点别名。
     */
    public static final String DENY_MIRROR_REDIS = "gm-risk-deny-mirror";

    /**
     * 快照发布口：决策面的结论投影成执行面可轮询的 {@code risk:snapshot:{group}}。
     *
     * <p>未配置镜像 Redis 时返回 {@link RiskSnapshotSink#NONE}：结论仍然落库（审核 / 流水），
     * 只是不下发到运行期。
     */
    private static RiskSnapshotSink snapshotSink(GmRiskProperties properties) {
        GmRiskProperties.DenyMirror mirror = properties.denyMirror();
        if (mirror == null || !mirror.configured()) {
            return RiskSnapshotSink.NONE;
        }
        return new RedisRiskSnapshotSink(RedisManager.instance().getRedisNode(DENY_MIRROR_REDIS),
                properties.decisionPlane().snapshotGroup());
    }

    /**
     * 策略：优先读 {@code gm.risk.policy.file}（每款游戏一份），缺省用内置默认。
     *
     * <p>文件缺失或为空时用默认值并记 WARN（不因为没配策略就让决策面起不来）；
     * 文件存在但格式/取值非法时<b>启动失败</b>：配错阈值比不配更危险。
     */
    private static RiskPolicy loadPolicy(GmRiskProperties properties) {
        String file = properties.policyFile();
        if (file == null || file.isBlank()) {
            return RiskPolicy.defaults();
        }
        java.nio.file.Path path = java.nio.file.Path.of(file.trim());
        if (!java.nio.file.Files.isRegularFile(path)) {
            org.slf4j.LoggerFactory.getLogger(GmRiskConfig.class)
                    .warn("策略文件不存在，使用内置默认：{}", path);
            return RiskPolicy.defaults();
        }
        try {
            return RiskPolicyCodec.decode(java.nio.file.Files.readString(path));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读取策略文件失败：" + path, e);
        }
    }

    @Bean
    public RiskReviewStore riskReviewStore(HikariDataSource gmAuditDataSource) {
        return new JdbcRiskReviewStore(new Jdbc(gmAuditDataSource));
    }

    @Bean
    public RiskActionStore riskActionStore(HikariDataSource gmAuditDataSource) {
        return new JdbcRiskActionStore(new Jdbc(gmAuditDataSource));
    }

    @Bean
    public RiskWhitelistStore riskWhitelistStore(HikariDataSource gmAuditDataSource) {
        return new JdbcRiskWhitelistStore(new Jdbc(gmAuditDataSource));
    }

    @Bean
    public RiskLoginDenyStore riskLoginDenyStore(HikariDataSource gmAuditDataSource) {
        return new JdbcRiskLoginDenyStore(new Jdbc(gmAuditDataSource));
    }

    @Bean
    public RiskAppealStore riskAppealStore(HikariDataSource gmAuditDataSource) {
        return new JdbcRiskAppealStore(new Jdbc(gmAuditDataSource));
    }

    /**
     * 登录拒绝镜像。
     *
     * <p>未配置 Redis 时返回 {@code null}：服务层据此在下发时给出明确错误。
     * 注册节点走 {@link RedisManager}（生命周期由它统一管理，关服时关闭）。
     */
    @Bean
    public RiskDenyMirror riskDenyMirror(GmRiskProperties properties) {
        GmRiskProperties.DenyMirror config = properties.denyMirror();
        if (config == null || !config.configured()) {
            return null;
        }
        RedisManager manager = RedisManager.instance();
        manager.init(java.util.List.of(new RedisNodeSpec(DENY_MIRROR_REDIS, config.host().trim(),
                config.port() <= 0 ? 6379 : config.port(), 0,
                8, 4, 1000L, true, 2000, 2000)));
        return new RedisRiskDenyMirror(manager.getRedisNode(DENY_MIRROR_REDIS), System::currentTimeMillis);
    }

    @Bean
    public GmRiskService gmRiskService(RiskReviewStore riskReviewStore, RiskActionStore riskActionStore,
                                       RiskWhitelistStore riskWhitelistStore,
                                       RiskLoginDenyStore riskLoginDenyStore,
                                       RiskAppealStore riskAppealStore,
                                       org.springframework.beans.factory.ObjectProvider<RiskDenyMirror> denyMirror,
                                       GmRiskProperties properties) {
        return new DefaultGmRiskService(riskReviewStore, riskActionStore, riskWhitelistStore,
                riskLoginDenyStore, riskAppealStore, denyMirror.getIfAvailable(), properties,
                System::currentTimeMillis);
    }

    /**
     * 证据汇聚点（决策面的输入）。
     *
     * <p>进程级单例：信号来源通过注入它提交证据，决策任务每轮取走。
     * 容量 10 万条足够覆盖 20 秒的间隔；满了丢最旧的并计数。
     */
    @Bean
    public RiskEvidenceCollector riskEvidenceCollector() {
        return new RiskEvidenceCollector(100_000);
    }

    /**
     * 最近有信号的实体索引（决策面的「看谁」）。
     *
     * <p>决策面不对 Redis 做键扫描：实体由运行时提示（内部接口）或执行面写入方登记，
     * 索引去重、有界、最旧的被淘汰。
     */
    @Bean
    public RecentEntityIndex riskRecentEntityIndex() {
        return new RecentEntityIndex(50_000);
    }

    /**
     * 本轮要看哪些实体：所有已注册的 {@link EntitySource} 合并（去重、有界、单个失败不影响其他）。
     *
     * <p>部署方注册额外来源（在线表、登录失败表、设备档案…）只需提供一个
     * {@link EntitySource} Bean，决策面无需改动。默认只有最近实体索引。
     */
    @Bean
    public EntitySource riskEntitySource(RecentEntityIndex recentEntityIndex,
                                         org.springframework.beans.factory.ObjectProvider<ExtraEntitySource> extraSources) {
        java.util.List<EntitySource> sources = new java.util.ArrayList<>();
        sources.add(recentEntityIndex);
        extraSources.orderedStream().forEach(sources::add);
        return EntitySources.of(EntitySources.DEFAULT_LIMIT, sources.toArray(EntitySource[]::new));
    }

    /**
     * 决策面信号读取端：复用登录拒绝镜像的会话 Redis 节点（两者必须指向同一实例与逻辑库）。
     *
     * <p>未配置 Redis 时返回 {@link com.zyd.game.risk.RiskSignalReader#NONE}：
     * 决策面没有证据来源，只会空转（调度默认也是关的）。
     *
     * <p>依赖 {@link RiskDenyMirror} 的 Provider 以保证节点先被注册（同一个 bean 方法里
     * {@code RedisManager.init} 之后才能 {@code getRedisNode}）。
     */
    @Bean
    public com.zyd.game.risk.RiskSignalReader riskSignalReader(
            org.springframework.beans.factory.ObjectProvider<RiskDenyMirror> denyMirror,
            GmRiskProperties properties) {
        // getIfAvailable() 触发 RiskDenyMirror 的创建（含 RedisManager.init），顺序在这里显式化。
        if (denyMirror.getIfAvailable() == null) {
            return com.zyd.game.risk.RiskSignalReader.NONE;
        }
        return new RedisRiskSignalReader(RedisManager.instance().getRedisNode(DENY_MIRROR_REDIS),
                properties.product(), RedisRiskSignalReader.DEFAULT_SOURCES);
    }

    /**
     * 决策面的执行层与调度。
     *
     * <p>只在 {@code gm.risk.decision-plane.enabled=true} 时创建。证据来源是按索引读回
     * Redis 里的实体信号（{@link RedisEvidenceSource}），读取失败只影响一轮。
     * 返回的 {@link RiskDecisionScheduler} 由 Spring 在关闭时调用 {@code close()}。
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(name = "gm.risk.decision-plane.enabled", havingValue = "true")
    public RiskDecisionScheduler riskDecisionScheduler(EntitySource entitySource,
                                                       com.zyd.game.risk.RiskSignalReader signalReader,
                                                       RiskReviewStore riskReviewStore,
                                                       RiskActionStore riskActionStore,
                                                       org.springframework.beans.factory.ObjectProvider<RiskActionHandler> actionHandler,
                                                       GmRiskProperties properties) {
        GmRiskProperties.DecisionPlane config = properties.decisionPlane();
        DecisionCooldown cooldown = new DecisionCooldown(
                config.cooldownMinutes() * 60_000L, 100_000);
        RiskDecisionService service = new RiskDecisionService(riskReviewStore, riskActionStore, cooldown,
                actionHandler.getIfAvailable(() -> RiskActionHandler.NONE),
                RiskGroup.of(config.snapshotGroup()));
        RedisEvidenceSource evidenceSource = new RedisEvidenceSource(signalReader,
                entitySource);
        RiskDecisionJob job = new RiskDecisionJob(evidenceSource, RiskRuleSet.defaults(),
                loadPolicy(properties), service, snapshotSink(properties), System::currentTimeMillis);
        RiskDecisionScheduler scheduler = new RiskDecisionScheduler(job, config.periodSeconds() * 1000L);
        scheduler.start();
        return scheduler;
    }
}
