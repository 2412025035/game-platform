package com.zyd.game.rpc.warzone.publish;

import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import javax.sql.DataSource;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.publish.PeriodicPublisher;
import com.zyd.game.misc.warzone.publish.PublicationSchedule;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.WarZonePublicationService;
import com.zyd.game.misc.warzone.publish.WarZoneRuleSource;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.warzone.WarZonePublishService;
import com.zyd.game.rpc.warzone.WarZoneQueryService;
import com.zyd.game.rpc.warzone.store.JdbcWarZoneStore;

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

    private final Config config;
    private final JdbcWarZoneStore store;
    private final WarZoneRuleSource rules;
    private final Supplier<ZoneDirectorySnapshot> directorySource;
    private final LogSink logSink;

    private final ScheduledExecutorService scheduler;
    private final PeriodicPublishDriver driver;

    private RpcServer rpcServer;
    private boolean started;

    public WarZonePublishRole(DataSource dataSource, Config config, WarZoneRuleSource rules,
                              Supplier<ZoneDirectorySnapshot> directorySource, LogSink logSink) {
        Objects.requireNonNull(dataSource, "dataSource");
        this.config = Objects.requireNonNull(config, "config");
        this.rules = Objects.requireNonNull(rules, "rules");
        this.directorySource = Objects.requireNonNull(directorySource, "directorySource");
        this.logSink = Objects.requireNonNull(logSink, "logSink");
        this.store = new JdbcWarZoneStore(dataSource);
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
    public synchronized int start() {
        if (started) {
            return rpcServer == null ? -1 : rpcServer.port();
        }
        int port = -1;
        if (config.grpcPort() > 0) {
            rpcServer = RpcServer.start(config.grpcPort(),
                    new WarZoneQueryService(store).bind(),
                    new WarZonePublishService(publicationService()).bind());
            port = rpcServer.port();
            logSink.log(LogLevel.INFO, "warzone.role.started",
                    Logs.fields("purpose", config.purpose(), "grpcPort", port,
                            "tickIntervalMs", config.tickIntervalMs()));
        } else {
            logSink.log(LogLevel.INFO, "warzone.role.started",
                    Logs.fields("purpose", config.purpose(), "grpcPort", -1,
                            "tickIntervalMs", config.tickIntervalMs()));
        }
        driver.start();
        started = true;
        return port;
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
    public synchronized void close() {
        if (!started) {
            shutdownExecutors();
            return;
        }
        started = false;
        driver.close();
        if (rpcServer != null) {
            rpcServer.close();
            rpcServer = null;
        }
        shutdownExecutors();
        logSink.log(LogLevel.INFO, "warzone.role.stopped",
                Logs.fields("purpose", config.purpose(), "tickCount", driver.tickCount(),
                        "failedTickCount", driver.failedTickCount()));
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
        return new WarZonePublicationService() {
            @Override
            public PartitionPlan preview(WarZoneRule rule, ZoneDirectorySnapshot directory, long basisMs) {
                return WarZonePartitionCalculator.plan(rule, directory, basisMs);
            }

            @Override
            public PublishResult publish(String purpose, PartitionPlan plan, long effectiveFromMs,
                                         long effectiveToMs, long expectedRevision, String operator,
                                         PublishMode mode) {
                return store.append(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision, operator, mode);
            }
        };
    }
}
