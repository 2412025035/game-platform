package com.zyd.game.gameserver.monitor;

import com.zyd.game.gameserver.config.ConfigCaches;
import com.zyd.game.rpc.core.RpcMetrics;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * <b>自有进程内计数 → Micrometer 的适配层</b>。
 *
 * <h2>为什么是「抓取时同步」而不是改调用点</h2>
 * {@link EngineCounterSink} 在调度器热路径上被调用，{@link RpcMetrics} 住在不依赖
 * Micrometer 的 {@code rpc-core}。保留这两个采集面、只在抓取前把已出现的序列注册成
 * {@link FunctionCounter}，可以：
 * <ul>
 *   <li>不让底座/热路径依赖监控库；</li>
 *   <li>不改变 GM {@code print_info} 的任何输出；</li>
 *   <li>避免「把累计值复制到另一个 Counter 后又被 sync 重复累加」——
 *       supplier 每次直接读原 {@code AtomicLong}，Micrometer 看到的就是当前累计值。</li>
 * </ul>
 *
 * <h2>键路径 → 指标名/标签</h2>
 * 现有键用 {@code |} 分隔，且已在 GM 与历史面板里使用，不能改：
 * <pre>
 *   SchedulerStatus|scheduler|jobType|SubmitTaskNum      → game.scheduler.submitted
 *   SchedulerStatus|scheduler|jobType|FinishedTaskNum    → game.scheduler.finished
 *   SchedulerStatus|scheduler|jobType|RunningTaskCostTimeNS → game.scheduler.running.seconds（÷1e9）
 *   SchedulerStatus|scheduler|jobType|TaskAsyncDelayTimeNS  → game.scheduler.async.delay.seconds（÷1e9）
 *   ConfigReload|common|failures                         → game.config.reload.failures
 *   Rpc|Call|service/method                              → game.rpc.calls
 *   Rpc|CallFailed|service/method|STATUS                 → game.rpc.call.failures
 *   Rpc|CallLatencyMs|service/method                      → game.rpc.call.latency.seconds（÷1000）
 * </pre>
 * 无法解析的键<b>跳过而不抛</b>：新增调用点若形状不同，不应让整个 {@code /metrics} 抓取失败；
 * 同时通过 {@code game.counter.bridge.skipped} 让这种漂移可见。
 *
 * <h2>并发</h2>
 * HTTP 抓取可能并发；{@link #synced} 以「序列名」去重，{@code computeIfAbsent} 保证
 * 同一序列只注册一次。注册失败（例如名字/标签非法）也会被记住并计入 skipped，
 * 避免每次抓取重复抛同一异常。
 */
final class LegacySeriesBridge {

    private static final char SEP = '|';

    /** 桥接需要的最小读取面：snapshot 用于发现新序列，value 用于注册累计值 supplier。 */
    interface SeriesReader {

        Map<String, Long> snapshot();

        long value(String key);
    }

    private final MeterRegistry registry;

    private final EngineCounterSink engineSink;

    private final SeriesReader engineReader;

    private final SeriesReader rpcReader;

    /** 已处理过的原始序列名（成功或永久跳过都算）。 */
    private final ConcurrentHashMap<String, Boolean> synced = new ConcurrentHashMap<String, Boolean>();

    private final java.util.concurrent.atomic.AtomicLong skipped =
            new java.util.concurrent.atomic.AtomicLong();

    LegacySeriesBridge(MeterRegistry registry, EngineCounterSink engineSink, RpcMetrics rpcMetrics) {
        this(registry, engineSink, new SeriesReader() {
            @Override
            public Map<String, Long> snapshot() {
                return engineSink.snapshot();
            }

            @Override
            public long value(String key) {
                return engineSink.value(key);
            }
        }, new SeriesReader() {
            @Override
            public Map<String, Long> snapshot() {
                return rpcMetrics.snapshot();
            }

            @Override
            public long value(String key) {
                return rpcMetrics.value(key);
            }
        });
    }

    /** 测试/离线组装：注入两个读取面。 */
    LegacySeriesBridge(MeterRegistry registry, EngineCounterSink engineSink,
                       SeriesReader engineReader, SeriesReader rpcReader) {
        this.registry = registry;
        this.engineSink = engineSink;
        this.engineReader = engineReader;
        this.rpcReader = rpcReader;
        Gauge.builder("game.counter.sink.series", engineSink, EngineCounterSink::seriesCount)
                .description("EngineCounterSink 当前已登记的序列数")
                .register(registry);
        FunctionCounter.builder("game.counter.sink.dropped", engineSink, EngineCounterSink::droppedCount)
                .description("被丢弃的计数调用次数（键非法 / 超序列上限 / 内部异常）")
                .register(registry);
        Gauge.builder("game.counter.bridge.skipped", skipped, java.util.concurrent.atomic.AtomicLong::doubleValue)
                .description("无法映射到 Prometheus 指标而被跳过的自有序列数")
                .register(registry);
        registerConfigReload("common");
        registerConfigReload("packageState");
    }

    /**
     * 把当前所有序列同步到 registry。每次抓取前调用；新 jobType / 新 RPC 方法
     * 在第一次出现后的下一次抓取中可见。
     */
    void sync() {
        for (Map.Entry<String, Long> entry : engineReader.snapshot().entrySet()) {
            syncEngine(entry.getKey());
        }
        for (Map.Entry<String, Long> entry : rpcReader.snapshot().entrySet()) {
            syncRpc(entry.getKey());
        }
    }

    // ------------------------------------------------------------------ EngineCounterSink

    private void syncEngine(String key) {
        if (synced.putIfAbsent(key, Boolean.TRUE) != null) {
            return;
        }
        try {
            String[] parts = split(key);
            if (parts.length == 4 && "SchedulerStatus".equals(parts[0])) {
                String scheduler = parts[1];
                String job = parts[2];
                String metric = parts[3];
                if ("SubmitTaskNum".equals(metric)) {
                    counter("game.scheduler.submitted", "调度作业提交次数",
                            Tags.of("scheduler", scheduler, "job", job),
                            () -> engineReader.value(key), 1.0);
                } else if ("FinishedTaskNum".equals(metric)) {
                    counter("game.scheduler.finished", "调度作业完成次数",
                            Tags.of("scheduler", scheduler, "job", job),
                            () -> engineReader.value(key), 1.0);
                } else if ("RunningTaskCostTimeNS".equals(metric)) {
                    counter("game.scheduler.running.seconds", "调度作业累计执行耗时（秒）",
                            Tags.of("scheduler", scheduler, "job", job),
                            () -> engineReader.value(key), 1.0 / 1_000_000_000.0);
                } else if ("TaskAsyncDelayTimeNS".equals(metric)) {
                    counter("game.scheduler.async.delay.seconds", "调度作业累计异步延迟（秒）",
                            Tags.of("scheduler", scheduler, "job", job),
                            () -> engineReader.value(key), 1.0 / 1_000_000_000.0);
                } else {
                    skip();
                }
                return;
            }
            if (parts.length == 3 && "ConfigReload".equals(parts[0]) && "failures".equals(parts[2])) {
                // ReloadFailureReporter 推入的是增量；这里作为「进程生命周期内由 reporter 累计的
                // 失败增量」暴露。缓存自身的累计值另由 game.config.reload.failures.total 暴露。
                counter("game.config.reload.reporter.failures",
                        "ReloadFailureReporter 推给计数出口的失败增量累计",
                        Tags.of("cache", parts[1]), () -> engineReader.value(key), 1.0);
                return;
            }
            skip();
        } catch (Throwable t) {
            // 单个坏序列不能影响其它指标。
            skip();
        }
    }

    private void registerConfigReload(String cache) {
        FunctionCounter.builder("game.config.reload.rounds", cache, ConfigCaches::reloadRounds)
                .description("配置缓存累计刷新轮数（含失败轮次）")
                .tag("cache", cache)
                .register(registry);
        FunctionCounter.builder("game.config.reload.failures.total", cache, ConfigCaches::reloadFailures)
                .description("配置缓存累计刷新失败次数（直接读缓存，未初始化时为 0）")
                .tag("cache", cache)
                .register(registry);
    }

    // ------------------------------------------------------------------ RpcMetrics

    private void syncRpc(String key) {
        if (synced.putIfAbsent(key, Boolean.TRUE) != null) {
            return;
        }
        try {
            String[] parts = split(key);
            // Rpc|Call|service/method
            if (parts.length == 3 && "Rpc".equals(parts[0]) && "Call".equals(parts[1])) {
                String[] sm = splitMethod(parts[2]);
                counter("game.rpc.calls", "RPC 调用次数",
                        Tags.of("service", sm[0], "method", sm[1]),
                        () -> rpcReader.value(key), 1.0);
                return;
            }
            // Rpc|CallFailed|service/method|STATUS
            if (parts.length == 4 && "Rpc".equals(parts[0]) && "CallFailed".equals(parts[1])) {
                String[] sm = splitMethod(parts[2]);
                counter("game.rpc.call.failures", "RPC 失败次数（按 gRPC 状态码）",
                        Tags.of("service", sm[0], "method", sm[1], "status", parts[3]),
                        () -> rpcReader.value(key), 1.0);
                return;
            }
            // Rpc|CallLatencyMs|service/method
            if (parts.length == 3 && "Rpc".equals(parts[0]) && "CallLatencyMs".equals(parts[1])) {
                String[] sm = splitMethod(parts[2]);
                counter("game.rpc.call.latency.seconds", "RPC 累计调用耗时（秒）",
                        Tags.of("service", sm[0], "method", sm[1]),
                        () -> rpcReader.value(key), 1.0 / 1000.0);
                return;
            }
            skip();
        } catch (Throwable t) {
            skip();
        }
    }

    // ------------------------------------------------------------------ 工具

    private void counter(String name, String description, Tags tags,
                         LongSupplier source, double scale) {
        FunctionCounter.builder(name, source, value -> value.getAsLong() * scale)
                .description(description)
                .tags(tags)
                .register(registry);
    }

    private void skip() {
        skipped.incrementAndGet();
    }

    static String[] split(String key) {
        // 保留空段：空段本身说明键非法，交给长度/取值判断后跳过。
        int count = 1;
        for (int i = 0; i < key.length(); i++) {
            if (key.charAt(i) == SEP) {
                count++;
            }
        }
        String[] parts = new String[count];
        int start = 0;
        int index = 0;
        for (int i = 0; i < key.length(); i++) {
            if (key.charAt(i) == SEP) {
                parts[index++] = key.substring(start, i);
                start = i + 1;
            }
        }
        parts[index] = key.substring(start);
        return parts;
    }

    /** gRPC method 形如 {@code helloworld.Greeter/SayHello}；没有 '/' 时整体作 method、service=unknown。 */
    private static String[] splitMethod(String serviceMethod) {
        int slash = serviceMethod.indexOf('/');
        if (slash <= 0 || slash == serviceMethod.length() - 1) {
            return new String[] {"unknown", serviceMethod};
        }
        return new String[] {serviceMethod.substring(0, slash), serviceMethod.substring(slash + 1)};
    }
}
