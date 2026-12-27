package com.zyd.game.gameserver.monitor;

import com.zyd.game.gameserver.log.MainLogger;
import com.zyd.game.rpc.core.RpcMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmInfoMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import io.micrometer.core.instrument.binder.system.UptimeMetrics;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * <b>指标出口的进程级持有者</b>：registry、JVM 指标、自有计数桥接、HTTP 服务与引擎回调。
 *
 * <h2>生命周期</h2>
 * {@link #startFromSettings()} 在引擎启动前调用；只有配置了 {@code metrics.port} 才创建实例。
 * {@link #closeCurrent()} 由 {@code EngineServerObserver.onServerDestroy()} 与 shutdown hook
 * 幂等调用。进程内只保留一个 current：GM/探针不直接持有本对象，关闭路径需要能找到它。
 *
 * <h2>公共标签：application + 可选 release_group</h2>
 * 多服部署由 Prometheus 的 {@code instance}（target 地址）区分；nodeId/zoneId 仍刻意不做标签。
 * M3 §4.2 起支持可选的进程侧 {@code release_group} 公共标签（{@link MetricsConfig#releaseGroup()}，
 * 默认空 = 不输出，保持旧 series 不变），用于直接抓取或本地排查时区分发布组；生产抓取侧标签
 * {@code deploy/monitoring/targets/game-server.yml} 仍是首要来源（同名标签以抓取侧为准）。
 */
public final class MetricsRuntime implements AutoCloseable {

    /** 公共应用名；与 loginserver/paymentserver 的服务名区分由各自配置负责。 */
    public static final String APPLICATION = "game-server";

    private static final AtomicReference<MetricsRuntime> CURRENT = new AtomicReference<MetricsRuntime>();

    private final MetricsConfig config;

    private final PrometheusMeterRegistry registry;

    private final LegacySeriesBridge bridge;

    private final MicrometerEngineMetrics engineMetrics;

    private final JvmGcMetrics gcMetrics;

    private MetricsHttpServer httpServer;

    private volatile boolean closed;

    private MetricsRuntime(MetricsConfig config) {
        this.config = config;
        this.registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        if (config.releaseGroup().isEmpty()) {
            this.registry.config().commonTags("application", APPLICATION);
        } else {
            // M3 §4.2：配置了进程组才追加 release_group 公共标签；默认空 = 序列与旧版完全一致。
            this.registry.config().commonTags("application", APPLICATION,
                    "release_group", config.releaseGroup());
        }
        this.gcMetrics = new JvmGcMetrics();
        new ClassLoaderMetrics().bindTo(registry);
        new JvmMemoryMetrics().bindTo(registry);
        new JvmThreadMetrics().bindTo(registry);
        new JvmInfoMetrics().bindTo(registry);
        this.gcMetrics.bindTo(registry);
        new ProcessorMetrics().bindTo(registry);
        new UptimeMetrics().bindTo(registry);
        this.bridge = new LegacySeriesBridge(registry, EngineCounterSink.INSTANCE, RpcMetrics.INSTANCE);
        this.engineMetrics = new MicrometerEngineMetrics(registry);
    }

    /**
     * 按系统属性 / XML 配置启动；未配置端口时返回空（不启用，不监听端口）。
     *
     * @throws IllegalArgumentException 配了但不合法
     * @throws IOException              端口无法绑定
     */
    public static Optional<MetricsRuntime> startFromSettings() throws IOException {
        Optional<MetricsConfig> configured = MetricsConfig.fromSettings();
        if (configured.isEmpty()) {
            return Optional.empty();
        }
        MetricsRuntime runtime = new MetricsRuntime(configured.get());
        try {
            runtime.httpServer = MetricsHttpServer.start(configured.get(), runtime);
            MetricsRuntime previous = CURRENT.getAndSet(runtime);
            if (previous != null && previous != runtime) {
                // 同一 JVM 内重复 launch（测试/特殊入口）不能留下两个 HTTP 端口。
                previous.close();
            }
            MainLogger.defaultLog.info("<MetricsRuntime> Prometheus 指标出口已启动：http://{}:{}/metrics"
                            + "（release_group={}，抓取前自动同步自有计数序列）",
                    configured.get().bindAddress(), runtime.httpServer.port(),
                    runtime.releaseGroup().isEmpty() ? "(未设置)" : runtime.releaseGroup());
            return Optional.of(runtime);
        } catch (IOException | RuntimeException e) {
            runtime.close();
            throw e;
        }
    }

    /** 当前实例；未启用时为空。 */
    public static MetricsRuntime current() {
        return CURRENT.get();
    }

    /** 关闭当前实例（幂等）；未启用时什么也不做。 */
    public static void closeCurrent() {
        MetricsRuntime runtime = CURRENT.getAndSet(null);
        if (runtime != null) {
            runtime.close();
        }
    }

    /** 引擎指标实现：启动时注册到 {@code GameServerEngine#setMetrics}。 */
    public MicrometerEngineMetrics engineMetrics() {
        return engineMetrics;
    }

    /** registry（测试与需要直接注册自定义指标的调用方使用）。 */
    public MeterRegistry registry() {
        return registry;
    }

    /** 进程侧 release_group 标签；未配置时为空串。 */
    public String releaseGroup() {
        return config.releaseGroup();
    }

    /** 实际监听端口；未启动 HTTP 时为 -1。 */
    public int port() {
        return httpServer == null ? -1 : httpServer.port();
    }

    /** 抓取前同步新序列，再渲染 Prometheus 文本。 */
    String scrape() {
        bridge.sync();
        return registry.scrape();
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (httpServer != null) {
            httpServer.close();
            httpServer = null;
        }
        try {
            gcMetrics.close();
        } catch (Throwable ignored) {
            // 关闭路径不抛。
        }
        registry.close();
        CURRENT.compareAndSet(this, null);
        MainLogger.defaultLog.info("<MetricsRuntime> Prometheus 指标出口已关闭");
    }
}
