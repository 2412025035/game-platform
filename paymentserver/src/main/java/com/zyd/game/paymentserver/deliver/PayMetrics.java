package com.zyd.game.paymentserver.deliver;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * 支付发货与对账的指标（经 {@link MeterRegistry} 输出，{@code /actuator/prometheus} 可抓）。
 *
 * <h2>为什么要指标而不是只看日志</h2>
 * 「钱收了、货没发」不会让进程报错，它表现为一个<b>不降的积压</b>：订单停在
 * {@code CREATED}/{@code UNKNOWN}，日志里只有零散的一条条记录。指标让这件事变成一个可以
 * 设阈值告警的数字。
 *
 * <h2>口径</h2>
 * <ul>
 *   <li>{@code pay_deliver_total{outcome,result}}：每次投递结论计数
 *       （{@code outcome} = COMMITTED/REJECTED/UNKNOWN，{@code result} = 业务结论码）；</li>
 *   <li>{@code pay_deliver_exhausted_total}：自动重试用尽、转人工的订单数；</li>
 *   <li>{@code pay_order_created} / {@code pay_order_unknown} / {@code pay_order_rejected}：
 *       各状态的当前积压（Gauge，由对账任务刷新）。</li>
 * </ul>
 *
 * <p><b>标签基数是有限的</b>：只用枚举式的 outcome 与业务结论码，不把 orderId 放进标签
 * （每单一个时间序列会把指标存储撑爆）。
 *
 * <p><b>Gauge 只注册一次</b>：每次刷新都新建 Gauge 会被注册表按 id 去重、丢后一个，
 * 于是值永远停在第一次。这里每个名字持有一个可变的 {@link AtomicLong}，刷新只改它的值。
 *
 * <p><b>并发</b>：{@link MeterRegistry}、{@link Counter} 与 {@link AtomicLong} 都线程安全；
 * {@link #noop()} 用于没装指标的测试。
 */
public final class PayMetrics {

    private final MeterRegistry registry;

    private final Map<String, AtomicLong> gauges = new ConcurrentHashMap<>();

    private final Map<String, Counter> deliveredCounters = new ConcurrentHashMap<>();

    private PayMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public static PayMetrics of(MeterRegistry registry) {
        return new PayMetrics(registry);
    }

    /** 没有注册表的实现：指标调用变成空操作（用例与最小部署）。 */
    public static PayMetrics noop() {
        return new PayMetrics(null);
    }

    /** 记一次投递结论。Counter 按 (outcome, resultCode) 缓存，避免每次投递重新构建并注册。 */
    public void delivered(String outcome, String resultCode) {
        if (registry == null) {
            return;
        }
        String safeOutcome = safe(outcome);
        String safeResult = safe(resultCode);
        String key = safeOutcome + '|' + safeResult;
        deliveredCounters.computeIfAbsent(key, ignored -> Counter.builder("pay_deliver")
                .tag("outcome", safeOutcome)
                .tag("result", safeResult)
                .register(registry))
                .increment();
    }

    /** 记一单「自动重试用尽、转人工」。 */
    public void deliverExhausted(String orderId, int retryCount) {
        if (registry == null) {
            return;
        }
        // orderId 不进标签（基数）：只计数，订单号在日志里。
        Counter.builder("pay_deliver_exhausted").register(registry).increment();
        org.slf4j.LoggerFactory.getLogger(PayMetrics.class)
                .warn("<PayMetrics> 订单 {} 自动重试已用尽（{} 次），转人工：按原 commandId 查权威结果",
                        orderId, retryCount);
    }

    /** 刷新各状态积压（Gauge）。由对账任务每轮调用。 */
    public void backlog(long created, long unknown, long rejected) {
        if (registry == null) {
            return;
        }
        set("pay_order_created", created);
        set("pay_order_unknown", unknown);
        set("pay_order_rejected", rejected);
    }

    private void set(String name, long value) {
        gauges.computeIfAbsent(name, key -> {
            AtomicLong holder = new AtomicLong();
            Gauge.builder(key, holder, AtomicLong::doubleValue).strongReference(true).register(registry);
            return holder;
        }).set(value);
    }

    private static String safe(String value) {
        if (value == null || value.isBlank()) {
            return "NONE";
        }
        // 标签值不允许超长：结论码本身很短，这里只是兜底。
        return value.length() <= 32 ? value : value.substring(0, 32);
    }
}
