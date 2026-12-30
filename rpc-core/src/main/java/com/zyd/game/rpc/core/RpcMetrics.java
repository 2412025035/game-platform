package com.zyd.game.rpc.core;

import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 跨进程调用的<b>进程内计数</b>：按「服务/方法 + 结果」聚合，供 GM 或运维读取。
 *
 * <p><b>为什么需要它</b>：RPC 层的失败当前只有日志与 {@link io.grpc.StatusRuntimeException}，
 * 回答不了「这条链路调了多少次、失败多少次、失败是什么状态」。旧 RMI 出口在 2026-11-16/17
 * 随外部引擎删除后，也没有任何历史调用数据可参考（RPC01 的「调用频率与失败率」一直缺证据）。
 *
 * <p><b>键口径</b>（分隔符 {@code |}，与 {@code EngineCounterSink} 一致）：
 * <pre>
 *   Rpc|Call|&lt;service&gt;/&lt;method&gt;                   调用次数
 *   Rpc|CallFailed|&lt;service&gt;/&lt;method&gt;|&lt;gRPC 状态码&gt;  失败次数（按状态码分）
 *   Rpc|CallLatencyMs|&lt;service&gt;/&lt;method&gt;            累计耗时（毫秒）
 * </pre>
 * 成功调用只记 {@code Call} 与耗时；失败额外记一个 {@code CallFailed} 分片，
 * 于是「DEADLINE_EXCEEDED 多」与「UNAVAILABLE 多」能分开看。
 *
 * <p><b>为什么不记在 {@code EngineCounterSink}</b>：{@code rpc-core} 是跨进程底座，
 * 不依赖 {@code mainserver}（也不该依赖）；{@code EngineCounterSink} 住在 mainserver 的
 * {@code monitor} 包。两边各自独立，由消费方按需把本类读数接进 GM 输出。
 *
 * <p><b>开销与上界</b>：每次调用两次哈希查找 + 原子加法，在 RPC 边界上可忽略；
 * 序列数按「协议面方法数 × 状态码数」封顶，不需要动态上限。
 *
 * <p><b>并发</b>：{@link ConcurrentHashMap} + {@link AtomicLong}；读数不加锁，只保证逐项一致。
 */
public final class RpcMetrics {

    /** 进程内唯一出口：{@link RpcChannel} 与 {@link RpcServer} 的拦截器都写它。 */
    public static final RpcMetrics INSTANCE = new RpcMetrics();

    static final String PREFIX = "Rpc";
    static final String CALL = "Call";
    static final String CALL_FAILED = "CallFailed";
    static final String LATENCY_MS = "CallLatencyMs";

    private final ConcurrentHashMap<String, AtomicLong> series;

    private RpcMetrics() {
        this(new ConcurrentHashMap<String, AtomicLong>());
    }

    /** 用例注入故障 map 以验证监控异常不会冒泡到 RPC 调用链；生产只用 {@link #INSTANCE}。 */
    RpcMetrics(ConcurrentHashMap<String, AtomicLong> series) {
        this.series = series;
    }

    /** 用例用：每个测试拿一个独立实例，互不影响（生产只用 {@link #INSTANCE}）。 */
    static RpcMetrics newInstance() {
        return new RpcMetrics();
    }

    /** 记一次成功或失败的调用（失败必须给 gRPC 状态码名）。 */
    void record(String method, long latencyMs, String failureStatus) {
        increment(CALL, method);
        add(LATENCY_MS, latencyMs, method);
        if (failureStatus != null) {
            increment(CALL_FAILED, method, failureStatus);
        }
    }

    private void increment(String kind, String method, String... extra) {
        add(kind, 1L, method, extra);
    }

    private void add(String kind, long delta, String method, String... extra) {
        try {
            StringBuilder name = new StringBuilder(48).append(PREFIX).append('|').append(kind).append('|').append(method);
            for (String part : extra) {
                name.append('|').append(part);
            }
            series.computeIfAbsent(name.toString(), key -> new AtomicLong()).addAndGet(delta);
        } catch (Throwable ignored) {
            // 观测绝不把异常抛回 RPC 调用链（正常完成、失败与异常分支都直接调用本类）。
        }
    }

    /** 当前读数（键路径 → 值，按键升序）。耗时序列的值是累计毫秒。 */
    public SortedMap<String, Long> snapshot() {
        SortedMap<String, Long> copy = new TreeMap<String, Long>();
        for (Map.Entry<String, AtomicLong> entry : series.entrySet()) {
            copy.put(entry.getKey(), entry.getValue().get());
        }
        return copy;
    }

    /** 已登记的序列数。 */
    public int seriesCount() {
        return series.size();
    }

    /**
     * 读取单条序列的当前值；不存在时返回 {@code 0}。
     *
     * <p>供 mainserver 的 Prometheus 桥接以 {@code FunctionCounter} 直接绑定累计值；
     * 与 {@code EngineCounterSink#value} 同一用途，避免抓取时复制后重复累加。
     */
    public long value(String seriesName) {
        AtomicLong counter = series.get(seriesName);
        return counter == null ? 0L : counter.get();
    }
}
