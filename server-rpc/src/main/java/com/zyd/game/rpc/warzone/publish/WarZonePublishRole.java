package com.zyd.game.rpc.warzone.publish;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.misc.warzone.publish.PeriodicPublisher;
import com.zyd.game.misc.warzone.publish.PublicationSchedule;
import com.zyd.game.misc.warzone.publish.WarZonePublicationService;
import com.zyd.game.misc.warzone.publish.WarZoneRuleSource;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.warzone.PlacementControlService;
import com.zyd.game.rpc.warzone.PlacementQueryService;
import com.zyd.game.rpc.warzone.WarZonePublishService;
import com.zyd.game.rpc.warzone.WarZoneQueryService;
import com.zyd.game.rpc.warzone.store.JdbcCrossNodeStore;
import com.zyd.game.rpc.warzone.store.JdbcPlacementPolicyStore;
import com.zyd.game.rpc.warzone.store.JdbcPlacementStore;
import com.zyd.game.rpc.warzone.store.JdbcShardLeaseStore;
import com.zyd.game.rpc.warzone.store.JdbcWarZoneStore;

import javax.sql.DataSource;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * <b>受控发布角色的组合根</b>：把「存储 + 发布服务 + 调度 + 协议面 + 日志出口」装配起来。
 *
 * <p><b>它只做装配，不含业务</b>：判定在 {@code misc}（{@code PeriodicPublisher} / {@code PublicationSchedule}），
 * SQL 在 {@link JdbcWarZoneStore}，节拍在 {@link PeriodicPublishDriver}，日志形状在 {@code base-util}。
 * 这里唯一值得看的是<b>启动与关闭的顺序</b>。
 *
 * <p><b>依赖为什么全部由外部注入</b>：{@code DataSource}（连接池与驱动）、{@code WarZoneRuleSource}
 * （规则从哪来）、{@code Supplier<ZoneDirectorySnapshot>}（目录从哪来）、{@code LogSink}（日志往哪打）
 * —— 这四样都是部署决定，本类不猜。也因此它可以用内存替身在用例里跑通整条链。
 *
 * <p><b>启动顺序</b>：先起 gRPC（{@code grpcPort > 0} 时），再启动调度。
 * 反过来的话，首轮 tick 发布成功后可能立刻有客户端来查，而服务端还没在监听。
 *
 * <p><b>关闭顺序（逆序）</b>：停调度 → 关 gRPC → <b>不关</b> {@code DataSource}（它由调用方创建、也由调用方关）。
 * 先停调度是为了「不再产生新的写入」，再关服务端是为了「不再接新的调用」——
 * 反过来的话，关服务端期间调度可能正好发一轮，而客户端已经收到「服务不可用」。
 *
 * <p><b>并发</b>：{@link #start()} 幂等；{@link #close()} 可重复调用。
 */
public final class WarZonePublishRole implements AutoCloseable {

    /**
     * 发布角色的运行参数。
     *
     * @param purpose       用途（一个角色负责一个用途；多个用途就起多个角色，避免调度互相干扰）
     * @param offset        周期对齐用的时区（显式给，不读系统默认）
     * @param periodDays    周期长度（天）
     * @param leadTimeMs    提前量：生效前多久允许发布
     * @param prepareByMs   准备截止：生效前多久必须已经发布（必须小于 {@code leadTimeMs}）
     * @param tickIntervalMs 调度间隔
     * @param grpcPort      gRPC 端口；{@code 0} = 不对外提供服务（只跑调度，适合被动作业）
     */
    public record Config(String purpose, ZoneOffset offset, int periodDays, long leadTimeMs, long prepareByMs,
                         long tickIntervalMs, int grpcPort) {

        public Config {
            Objects.requireNonNull(purpose, "purpose");
            Objects.requireNonNull(offset, "offset");
            if (purpose.isBlank()) {
                throw new IllegalArgumentException("purpose 不能为空");
            }
            if (periodDays <= 0) {
                throw new IllegalArgumentException("periodDays 必须为正：" + periodDays);
            }
            if (prepareByMs >= leadTimeMs) {
                throw new IllegalArgumentException("prepareByMs 必须小于 leadTimeMs：否则允许发布的时间窗为空，"
                        + "任务永远在截止之后才被允许执行（prepareBy=" + prepareByMs + "，leadTime=" + leadTimeMs + "）");
            }
            if (tickIntervalMs <= 0) {
                throw new IllegalArgumentException("tickIntervalMs 必须为正：" + tickIntervalMs);
            }
            if (grpcPort < 0 || grpcPort > 65535) {
                throw new IllegalArgumentException("grpcPort 越界：" + grpcPort);
            }
        }

        PublicationSchedule schedule() {
            return new PublicationSchedule(purpose, offset, periodDays, leadTimeMs, prepareByMs);
        }
    }

    private static final long CLOSE_TIMEOUT_SECONDS = 5L;

    /** 巡检失败（异常）的结构化事件：与「没有备节点」分开，前者是缺陷、后者是容量问题。 */
    static final String EVENT_FAILOVER_TICK_FAILED = "cross.failover.tick_failed";

    /**
     * 承载分片与租约巡检的可选装配参数。
     *
     * <p><b>为什么是可选的</b>：只跑周期发布、暂时不接跨服的部署不该被迫起一套租约表与巡检。
     * 不传它 = 不绑承载服务的两个 service、不跑巡检，行为与 2026-11-05 版本完全一致。
     *
     * @param leaseTtlMs        租约有效期（续租间隔应约为它的三分之一）
     * @param failoverGraceMs   租约过期后到自动接管之间的宽限（防 GC / 网络抖动误切）
     * @param watchdogIntervalMs 巡检间隔
     * @param batchSize         单轮最多处理多少个过期分组
     */
    public record PlacementOptions(long leaseTtlMs, long failoverGraceMs, long watchdogIntervalMs, int batchSize) {

        public PlacementOptions {
            if (leaseTtlMs <= 0) {
                throw new IllegalArgumentException("leaseTtlMs 必须为正：" + leaseTtlMs);
            }
            if (failoverGraceMs < 0) {
                throw new IllegalArgumentException("failoverGraceMs 不能为负：" + failoverGraceMs);
            }
            if (watchdogIntervalMs <= 0) {
                throw new IllegalArgumentException("watchdogIntervalMs 必须为正：" + watchdogIntervalMs);
            }
            if (batchSize <= 0) {
                throw new IllegalArgumentException("batchSize 必须为正：" + batchSize);
            }
        }
    }

    private final Config config;
    private final JdbcWarZoneStore store;
    private final WarZoneRuleSource rules;
    private final Supplier<ZoneDirectorySnapshot> directorySource;
    private final LogSink logSink;

    private final ScheduledExecutorService scheduler;
    private final PeriodicPublishDriver driver;

    /** 互斥 {@link #start()} 与 {@link #close()}，避免重复起停与端口泄漏。 */
    private final ReentrantLock lifecycleLock = new ReentrantLock();

    private RpcServer rpcServer;
    private boolean started;

    private java.util.concurrent.ScheduledFuture<?> watchdogFuture;

    private final PlacementOptions placement;

    private final JdbcPlacementStore placementStore;

    private final JdbcCrossNodeStore nodeStore;

    private final JdbcPlacementPolicyStore policyStore;

    private final PlacementPublisher placementPublisher;

    private final LeaseManager leaseManager;

    private final LeaseWatchdog watchdog;

    public WarZonePublishRole(DataSource dataSource, Config config, WarZoneRuleSource rules,
                              Supplier<ZoneDirectorySnapshot> directorySource, LogSink logSink) {
        this(dataSource, config, rules, directorySource, logSink, null);
    }

    /**
     * @param placement 承载分片装配；{@code null} = 不启用（只跑周期发布，行为与旧版本一致）
     */
    public WarZonePublishRole(DataSource dataSource, Config config, WarZoneRuleSource rules,
                              Supplier<ZoneDirectorySnapshot> directorySource, LogSink logSink,
                              PlacementOptions placement) {
        Objects.requireNonNull(dataSource, "dataSource");
        this.config = Objects.requireNonNull(config, "config");
        this.rules = Objects.requireNonNull(rules, "rules");
        this.directorySource = Objects.requireNonNull(directorySource, "directorySource");
        this.logSink = Objects.requireNonNull(logSink, "logSink");
        this.placement = placement;
        this.store = new JdbcWarZoneStore(dataSource);
        if (placement != null) {
            this.placementStore = new JdbcPlacementStore(dataSource);
            this.nodeStore = new JdbcCrossNodeStore(dataSource);
            this.policyStore = new JdbcPlacementPolicyStore(dataSource);
            this.placementPublisher = new PlacementPublisher(placementStore, placementStore, policyStore, nodeStore,
                    new JdbcShardLeaseStore(dataSource), placement.leaseTtlMs());
            this.leaseManager = new LeaseManager(new JdbcShardLeaseStore(dataSource), policyStore, nodeStore,
                    placement.leaseTtlMs());
            this.watchdog = new LeaseWatchdog(leaseManager, placementPublisher, logSink,
                    new LeaseWatchdog.Config(placement.failoverGraceMs(), placement.batchSize(),
                            placement.leaseTtlMs()));
        } else {
            this.placementStore = null;
            this.nodeStore = null;
            this.policyStore = null;
            this.placementPublisher = null;
            this.leaseManager = null;
            this.watchdog = null;
        }
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "warzone-publish-tick");
            thread.setDaemon(true);
            return thread;
        });
        this.driver = new PeriodicPublishDriver(scheduler,
                new PeriodicPublisher(config.schedule(), rules, directorySource, publicationService(), store),
                config.tickIntervalMs(), System::currentTimeMillis, new LogSinkTickSink(logSink));
    }

    /**
     * 启动：gRPC（{@code grpcPort > 0} 时）→ 调度（首轮立即执行）。
     *
     * @return 实际监听的端口；未启动 gRPC 时为 {@code -1}
     */
    public int start() {
        lifecycleLock.lock();
        try {
            if (started) {
                return rpcServer == null ? -1 : rpcServer.port();
            }
            int port = -1;
            if (config.grpcPort() > 0) {
                if (placement == null) {
                    rpcServer = RpcServer.start(config.grpcPort(),
                            new WarZoneQueryService(store).bind(),
                            new WarZonePublishService(publicationService()).bind());
                } else {
                    // 承载服务的两个 service 与发布角色一起挂上来：它们共享同一个控制面库与同一份租约状态。
                    rpcServer = RpcServer.start(config.grpcPort(),
                            new WarZoneQueryService(store).bind(),
                            new WarZonePublishService(publicationService()).bind(),
                            new PlacementQueryService(placementStore, store).bind(),
                            new PlacementControlService(placementStore, placementPublisher, leaseManager, nodeStore,
                                    System::currentTimeMillis).bind());
                }
                port = rpcServer.port();
                logSink.log(LogLevel.INFO, "warzone.role.started",
                        Logs.fields("purpose", config.purpose(), "grpcPort", port,
                                "tickIntervalMs", config.tickIntervalMs(),
                                "placement", placement != null));
            } else {
                logSink.log(LogLevel.INFO, "warzone.role.started",
                        Logs.fields("purpose", config.purpose(), "grpcPort", -1,
                                "tickIntervalMs", config.tickIntervalMs(),
                                "placement", placement != null));
            }
            try {
                driver.start();
                if (watchdog != null) {
                    watchdogFuture = scheduler.scheduleWithFixedDelay(() -> {
                        try {
                            watchdog.tick(System.currentTimeMillis());
                        } catch (RuntimeException e) {
                            // 巡检异常不能让调度线程死掉：下一轮仍要跑，所以吞掉并记结构化事件。
                            logSink.log(LogLevel.ERROR, EVENT_FAILOVER_TICK_FAILED,
                                    Logs.fields("purpose", config.purpose(),
                                            "error", e.getClass().getSimpleName() + " - " + e.getMessage()));
                        }
                    }, placement.watchdogIntervalMs(), placement.watchdogIntervalMs(), TimeUnit.MILLISECONDS);
                }
            } catch (RuntimeException e) {
                // 启动中途失败要把已经起的那半截收回去：否则端口一直被占着，而 started 仍是 false，
                // close() 只关线程池、不关服务端 —— 表现是「启动失败后重试一直报端口占用」。
                if (rpcServer != null) {
                    rpcServer.close();
                    rpcServer = null;
                }
                throw e;
            }
            started = true;
            return port;
        } finally {
            lifecycleLock.unlock();
        }
    }

    /** 手动触发一轮（运维命令用；与调度共用同一路径）。 */
    public void tickNow() {
        driver.tickNow();
    }

    /** 已发布的存储（供运维核对/用例断言）。 */
    public JdbcWarZoneStore store() {
        return store;
    }

    /** 成功/失败的轮数，供监控抓取。 */
    public long tickCount() {
        return driver.tickCount();
    }

    public long failedTickCount() {
        return driver.failedTickCount();
    }

    @Override
    public void close() {
        lifecycleLock.lock();
        try {
            if (!started) {
                shutdownExecutors();
                return;
            }
            started = false;
            if (watchdogFuture != null) {
                watchdogFuture.cancel(false);
                watchdogFuture = null;
            }
            driver.close();
            if (rpcServer != null) {
                rpcServer.close();
                rpcServer = null;
            }
            shutdownExecutors();
            logSink.log(LogLevel.INFO, "warzone.role.stopped",
                    Logs.fields("purpose", config.purpose(), "tickCount", driver.tickCount(),
                            "failedTickCount", driver.failedTickCount()));
        } finally {
            lifecycleLock.unlock();
        }
    }

    private void shutdownExecutors() {
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /** 发布服务：预览走计算器、发布走仓储（与人工路径共用同一个入口，见任务书 §8.4）。 */
    private WarZonePublicationService publicationService() {
        return new StoreBackedPublicationService(store);
    }
}
