package com.zyd.game.gameserver.risk;

import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.db.shard.ShardRouters;
import com.zyd.game.gameserver.db.shard.UserShardCatalog;
import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SchedulerManager;
import com.zyd.game.gameserver.writebehind.GameParamsFlushSource;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;
import com.zyd.game.misc.storage.append.Outbox;
import com.zyd.game.misc.key.RedisNames;
import com.zyd.game.misc.writebehind.FlushNotice;
import com.zyd.game.misc.writebehind.FlushRegistry;
import com.zyd.game.risk.RiskEntitySignal;
import com.zyd.game.risk.RiskFactAggregator;
import com.zyd.game.risk.RiskScoringRules;
import com.zyd.game.risk.RiskSignalIntervalTracker;
import com.zyd.game.risk.RiskSignalSamplingPolicy;

/**
 * <b>风控行为信号扩展</b>：装配「采集 → 有界队列 → 批量落库」这条链路。
 *
 * <h2>为什么单独一个 Extension</h2>
 * 信号是分析数据，不该与物品 / 邮箱的生命周期绑在一起：它有自己的写队列、刷库间隔
 * 与关服排空预算，也有自己的开关（没配就整体关闭，热路径零开销）。
 *
 * <h2>yaml 顺序</h2>
 * 排在 {@code ItemStoreExtension} 之后：两者都用 {@code DbManager} 的连接池，
 * destroy 逆序时本扩展先停，信号不会打到正在关闭的库上。
 *
 * <h2>开关</h2>
 * 没有开关参数，进程里装了本扩展就是开启；不想要就在 yaml 里删掉这一行。
 * 采样率可用运营参数 {@code risksignal.normalSampleRate} 等调整（见 {@link #loadSampling()}）。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用；
 * 刷库在调度线程上。
 */
public final class RiskSignalExtension extends Extension {

    /**
     * 装配期上下文（引擎门面）：守卫要装到分发器上，指令分类表要从已注册的监听器里扫。
     * 与 {@code RoomExtension} 同一写法：只在 {@code setServerContext} 里赋值，此后只读。
     */
    private com.zyd.game.engine.GameServerEngine engine;

    /** 内存队列容量（条）。10 万条约十几 MB，足够吸收一次批量活动的高峰。 */
    private static final int JOURNAL_CAPACITY = 100_000;

    /** 每批写入的行数。 */
    private static final int JOURNAL_BATCH = 500;

    /** outbox 单段上限（字节）。 */
    private static final long OUTBOX_SEGMENT_BYTES = 4L * 1024 * 1024;

    /** outbox 全部段的上限（字节）：到顶后采集显式丢弃并计数，绝不阻塞。 */
    private static final long OUTBOX_MAX_BYTES = 128L * 1024 * 1024;

    /** 间隔跟踪的键上限（玩家 × 指令）。 */
    private static final int INTERVAL_KEYS = 200_000;

    /** 机械度阈值默认值：与 {@link RiskScoringRules} 的默认一致；{@code >= 1} 等于关闭。 */
    private static final double DEFAULT_LIKENESS_FOR_L2 = 0.9;

    /** 聚合窗口：一分钟内的行为足以刻画「机械化」，再长会把人工处理后的旧劣迹也算进来。 */
    private static final long AGGREGATE_WINDOW_MS = 60_000L;

    /** 关服排空的预算（毫秒）：信号是可丢的分析数据，不需要物品那种重试力度。 */
    private static final long DRAIN_BUDGET_MS = 3_000L;

    private AppendOnlyJournal<RiskSignal> journal;

    private Outbox<RiskSignal> outbox;

    private FlushRegistry registry;

    private Future<?> flushJob;

    /** 聚合事实（评分输入）：与采集器共用同一个实例。 */
    private final RiskFactAggregator aggregator =
            new RiskFactAggregator(AGGREGATE_WINDOW_MS, INTERVAL_KEYS);

    /**
     * 近期指令序列（机械度输入）：与聚合器吃同一条事实流，内存有界。
     * 只留最近 10 分钟、每人最多 60 条。
     */
    private final com.zyd.game.risk.SequenceFeatureAggregator sequences =
            new com.zyd.game.risk.SequenceFeatureAggregator(10 * 60_000L, 60, 100_000,
                    System::currentTimeMillis);

    public RiskSignalExtension(int id) {
        super(id);
    }

    @Override
    public void setServerContext(com.zyd.game.engine.api.ServerContext server) {
        if (server instanceof com.zyd.game.engine.GameServerEngine gameServerEngine) {
            this.engine = gameServerEngine;
        }
        super.setServerContext(server);
    }

    private java.util.concurrent.Future<?> kickJob;

    @Override
    public void init() {
        // 写模式声明必须先于仓储构造：AppendOnlyJournal 构造期的 WriteModeGuard 按它判断。
        PlatformWriteModes.ensureRegistered();

        UserShardCatalog router = ShardRouters.userCatalog(
                ZoneService.instance::getUserDbRouteTable, "risk_signal_log");
        outbox = new Outbox<>(java.nio.file.Path.of(outboxDirectory()), "risk-signal",
                RiskSignal.CODEC, OUTBOX_SEGMENT_BYTES, OUTBOX_MAX_BYTES);
        journal = new AppendOnlyJournal<>("risk_signal_log",
                new RiskSignalJournalSink(router), RiskSignal.CODEC,
                JOURNAL_CAPACITY, JOURNAL_BATCH, outbox);

        RiskSignalRecorder recorder = new RiskSignalRecorder(journal,
                new RiskSignalIntervalTracker(INTERVAL_KEYS), loadSampling(),
                System::currentTimeMillis, aggregator, sequences);
        RiskSignalRuntime.install(recorder);

        registry = new FlushRegistry(new GameParamsFlushSource())
                .register(new RiskSignalFlushTarget(journal));
        flushJob = SchedulerManager.Schedulor.register(new JobContext(this::flushTick,
                ScheduleType.WithFixedDelay, FlushRegistry.TICK_MS, FlushRegistry.TICK_MS,
                TimeUnit.MILLISECONDS, "RiskSignalFlush"));
        // 在线并发检测：只计算并发布结果，同 IP 多号的玩家补一条全采信号；不做任何处置。
        RiskOnlineConcurrencyJob.register(RiskOnlineConcurrencyJob.DEFAULT_PERIOD_SECONDS);
        // 本地评分：把聚合事实算成档位（最高 L3），与远端快照取较高者；同时把实体信号
        // 发布到会话 Redis，作为 GM 决策面的输入（Redis 不可用时只记 WARN，不影响评分）。
        RiskScoringJob.register(aggregator, loadScoringRules(), sequences,
                signalWriter(), RiskScoringJob.DEFAULT_PERIOD_SECONDS);
        // 执行面闭环（P4）：守卫装到分发器、快照轮询、封禁踢人。
        installGuard();
        installSnapshotPolling();
        kickJob = SchedulerManager.Schedulor.register(new JobContext(RiskKickJob.production(),
                ScheduleType.WithFixedDelay,
                RiskKickJob.DEFAULT_PERIOD_SECONDS * 1000L, RiskKickJob.DEFAULT_PERIOD_SECONDS * 1000L,
                TimeUnit.MILLISECONDS, "RiskKick"));
        EngineLogger.defaultLog.info("<RiskSignalExtension> 行为信号采集已启用："
                + "队列 {}、批量 {}、采样 {}（热路径只入队，写库在调度线程）",
                JOURNAL_CAPACITY, JOURNAL_BATCH, loadSampling());
    }

    /**
     * 把 {@link RiskGuard} 装成引擎的请求守卫。
     *
     * <p><b>为什么在这里扫分类表</b>：分类信息在监听器实例的注解上，而本扩展在 yaml 里排在所有
     * 业务扩展之后（{@code extension.yaml} 的顺序即 init 顺序），此时监听器已全部注册完毕。
     * 重复注册同一 cmd 时后者覆盖前者，与分发器「同 cmd 只保留最后一个监听器」一致。
     */
    private void installGuard() {
        if (engine == null) {
            EngineLogger.defaultLog.warn("<RiskSignalExtension> 没有引擎上下文，风控守卫未安装");
            return;
        }
        RiskCommandRegistry registry = new RiskCommandRegistry();
        var dispatcher = engine.getExtensionManager()
                .getRequestDispatcher(com.zyd.game.engine.api.extension.request.CmdRequestType.PROTOBUF);
        if (dispatcher != null) {
            for (Object listeners : dispatcher.listenerInstances()) {
                registry.register(listeners);
            }
        }
        RiskGuard guard = new RiskGuard(registry, RiskRuntime::levelOf, RiskRuntime::disabledFeatures,
                new RiskRejectionNotifier(serverContext()),
                new RiskSignalListener(RiskSignalRuntime::recorder, environment()));
        engine.getExtensionManager().setRequestGuard(guard);
        EngineLogger.defaultLog.info("<RiskSignalExtension> 风控守卫已安装（已分类指令 {} 条）", registry.size());
    }

    /** 快照轮询：读 {@code risk:snapshot:{group}} 发布到 {@link RiskRuntime}，15 秒一轮、固定延迟。 */
    private void installSnapshotPolling() {
        Zone zone;
        try {
            zone = ZoneService.instance.getDefaultZone();
        } catch (RuntimeException e) {
            zone = null;
        }
        if (zone == null) {
            EngineLogger.defaultLog.warn("<RiskSignalExtension> 没有默认区服，快照轮询未启动");
            return;
        }
        RedisNode redis;
        try {
            redis = zone.getRedisNode(RedisNames.SESSION);
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<RiskSignalExtension> 会话 Redis 不可用，快照轮询未启动：{}",
                    e.getMessage());
            return;
        }
        RiskRefreshJob.register(new RiskSnapshotPoller(redis, snapshotGroup()),
                RiskRefreshJob.DEFAULT_PERIOD_SECONDS);
    }

    /** 快照分组：运营参数 {@code risksignal.snapshotGroup}，默认 {@code default}（与登录服一致）。 */
    private String snapshotGroup() {
        return new GameParamsFlushSource().text(RiskSignalFlushTarget.NAME, "snapshotGroup")
                .map(String::trim).filter(text -> !text.isEmpty())
                .orElse(com.zyd.game.risk.RiskSnapshotKeys.DEFAULT_GROUP);
    }

    /** 白名单环境名：优先 {@code Config_Env}，缺失用 {@code prod}（与 {@link RiskSignalListener} 一致）。 */
    private String environment() {
        String env = com.zyd.game.gameserver.config.AppConfig.get("Config_Env");
        return env == null || env.isBlank() ? "prod" : env;
    }

    private com.zyd.game.engine.api.ServerContext serverContext() {
        return engine == null ? null : engine;
    }

    @Override
    public void destroy() {
        Future<?> kick = kickJob;
        kickJob = null;
        if (kick != null) {
            kick.cancel(false);
        }
        RiskSignalRuntime.uninstall();
        RiskOnlineConcurrency.reset();
        Future<?> job = flushJob;
        flushJob = null;
        if (job != null) {
            job.cancel(false);
        }
        FlushRegistry current = registry;
        registry = null;
        if (current != null) {
            FlushRegistry.DrainResult result = current.drainOnShutdown(DRAIN_BUDGET_MS);
            if (!result.clean()) {
                // 信号不是玩家资产：丢一批只影响分析，不影响任何人。保留 outbox 段，下次启动回放。
                EngineLogger.defaultLog.warn("<RiskSignalExtension> 关服排空未完成（{} 轮，剩 {} 条：{}）："
                                + "内存部分会丢，已溢出的段保留在 {}，下次启动自动回放",
                        result.attempts(), result.remaining(), result.lastError(),
                        java.nio.file.Path.of(outboxDirectory()).toAbsolutePath().normalize());
            }
        }
        Outbox<RiskSignal> currentOutbox = outbox;
        outbox = null;
        if (currentOutbox != null) {
            try {
                currentOutbox.close();
            } catch (RuntimeException e) {
                EngineLogger.defaultLog.warn("<RiskSignalExtension> 关闭 outbox 时出错：{}", e.getMessage());
            }
        }
        journal = null;
    }

    /**
     * 采样策略：默认值之上用运营参数覆盖。
     *
     * <p>键：{@code risksignal.normalSampleRate} / {@code risksignal.valueSampleRate} /
     * {@code risksignal.disposedSampleRate}（0~1）。参数缺失或非法时保留默认值并记 WARN ——
     * 采集是附加能力，不能因为一个坏参数让扩展起不来。
     */
    private RiskSignalSamplingPolicy loadSampling() {
        GameParamsFlushSource params = new GameParamsFlushSource();
        RiskSignalSamplingPolicy defaults = RiskSignalSamplingPolicy.DEFAULT;
        return new RiskSignalSamplingPolicy(
                rate(params, "normalSampleRate", defaults.normalRate()),
                rate(params, "valueSampleRate", defaults.valueRate()),
                rate(params, "disposedSampleRate", defaults.disposedRate()));
    }

    /**
     * 评分规则：默认阈值之上用运营参数覆盖机械度阈值。
     *
     * <p>键：{@code risksignal.sequenceLikenessForL2}（0~1；{@code >= 1} 等于关闭机械度加分）。
     * 参数缺失或非法时保留默认值并记 WARN，与采样参数的取舍一致。
     */
    private RiskScoringRules loadScoringRules() {
        GameParamsFlushSource params = new GameParamsFlushSource();
        double threshold = rate(params, "sequenceLikenessForL2", DEFAULT_LIKENESS_FOR_L2);
        return new RiskScoringRules(RiskScoringRules.RuleThresholds.DEFAULT, threshold);
    }

    /**
     * 决策面信号写入端：会话 Redis 可用时返回覆盖写实现，否则返回 {@link RiskSignalWriter#NONE}。
     *
     * <p>取不到 zone / Redis 只说明「这个部署没有共享存储」，不是错误：本地评分照常。
     */
    private com.zyd.game.risk.RiskSignalWriter signalWriter() {
        try {
            var zone = ZoneService.instance.getDefaultZone();
            if (zone == null) {
                return com.zyd.game.risk.RiskSignalWriter.NONE;
            }
            return new RedisRiskSignalWriter(zone.getRedisNode(RedisNames.SESSION),
                    product(), RiskEntitySignal.DEFAULT_TTL_SECONDS);
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<RiskSignalExtension> 决策面信号写入未启用：{}", e.getMessage());
            return com.zyd.game.risk.RiskSignalWriter.NONE;
        }
    }

    /**
     * 产品短名：信号键的前缀 {@code rs:<product>:sig:...}。
     *
     * <p>键：{@code risksignal.product}（运营参数表 {@code risksignal}）。多款游戏共用一个 Redis 时
     * 必须各不相同；缺失时用 {@code default}（本地开发）。
     */
    private String product() {
        GameParamsFlushSource params = new GameParamsFlushSource();
        return params.text(RiskSignalFlushTarget.NAME, "product")
                .map(String::trim)
                .filter(text -> !text.isEmpty())
                .orElse(RiskEntitySignal.DEFAULT_PRODUCT);
    }

    private static double rate(GameParamsFlushSource params, String key, double fallback) {
        java.util.Optional<String> raw = params.text(RiskSignalFlushTarget.NAME, key);
        if (raw.isEmpty()) {
            return fallback;
        }
        try {
            double parsed = Double.parseDouble(raw.get().trim());
            if (parsed >= 0.0 && parsed <= 1.0) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
            // 落到下面的 WARN。
        }
        EngineLogger.defaultLog.warn("<RiskSignalExtension> 运营参数 {}.{}={} 不是 [0,1] 的数，按默认值 {}",
                RiskSignalFlushTarget.NAME, key, raw.get(), fallback);
        return fallback;
    }

    private void flushTick() {
        FlushRegistry current = registry;
        if (current == null) {
            return;
        }
        try {
            current.tick();
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<RiskSignalExtension> 刷库节拍出错（下一轮继续）：{}", e.getMessage());
        } finally {
            // 不使用 FlushRuntime：它是物品模块的进程级持有者，两个模块不能共用一个槽位。
            for (FlushNotice notice : current.drainNotices()) {
                if (notice.warning()) {
                    EngineLogger.defaultLog.warn("<RiskSignal> {}", notice.message());
                } else {
                    EngineLogger.defaultLog.info("<RiskSignal> {}", notice.message());
                }
            }
        }
    }

    /**
     * outbox 目录：默认放在引擎运行时目录（与 port.txt / pid.txt 同处，见 {@code ServerLauncher}），
     * 不再落在工作目录下；可用 {@code -Dcom.zyd.game.riskOutboxDir} 覆盖。
     *
     * <p><b>必须放在本地持久卷</b>：它是「库不可用时也不丢审计行」的最后一级缓冲；
     * NFS 上多节点共享 append 不可靠。
     */
    private static String outboxDirectory() {
        String configured = System.getProperty("com.zyd.game.riskOutboxDir");
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        return java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "mainserver-runtime",
                "risk-outbox").toString();
    }
}
