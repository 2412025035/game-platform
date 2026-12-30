package com.zyd.game.paymentserver.deliver;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * 指标口径的最小守卫：计数累加、Gauge 刷新取最新值（不是第一次注册的值）。
 */
public class PayMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private final PayMetrics metrics = PayMetrics.of(registry);

    @Test
    public void deliverOutcomeCountsByOutcomeAndResult() {
        metrics.delivered("COMMITTED", "OK");
        metrics.delivered("COMMITTED", "OK");
        metrics.delivered("UNKNOWN", "TRANSPORT");

        assertEquals(2.0, registry.get("pay_deliver").tag("outcome", "COMMITTED").tag("result", "OK")
                .counter().count());
        assertEquals(1.0, registry.get("pay_deliver").tag("outcome", "UNKNOWN").tag("result", "TRANSPORT")
                .counter().count());
    }

    @Test
    public void backlogGaugeReflectsLatestValue() {
        metrics.backlog(5, 1, 0);
        assertEquals(5.0, registry.get("pay_order_created").gauge().value());

        // 第二次刷新必须覆盖第一次：新建 Gauge 会被去重而丢掉，值就永远停在 5。
        metrics.backlog(2, 3, 1);
        assertEquals(2.0, registry.get("pay_order_created").gauge().value());
        assertEquals(3.0, registry.get("pay_order_unknown").gauge().value());
        assertEquals(1.0, registry.get("pay_order_rejected").gauge().value());
        assertEquals(1, registry.getMeters().stream()
                .filter(m -> m.getId().getName().equals("pay_order_created")).count(), "同名 Gauge 只注册一次");
    }

    @Test
    public void blankTagsAreNormalized() {
        metrics.delivered(null, "");
        assertEquals(1.0, registry.get("pay_deliver").tag("outcome", "NONE").tag("result", "NONE")
                .counter().count());
    }

    @Test
    public void deliveredCountersAreCachedPerTagPair() {
        metrics.delivered("COMMITTED", "OK");
        metrics.delivered("COMMITTED", "OK");
        metrics.delivered("UNKNOWN", "TRANSPORT");

        assertEquals(2, registry.getMeters().stream()
                .filter(m -> m.getId().getName().equals("pay_deliver")).count(),
                "每次投递不应重新构建并注册同名 Counter");
        assertEquals(2.0, registry.get("pay_deliver").tag("outcome", "COMMITTED").tag("result", "OK")
                .counter().count());
    }

    @Test
    public void noopAcceptsEverythingWithoutRegistry() {
        PayMetrics.noop().delivered("COMMITTED", "OK");
        PayMetrics.noop().deliverExhausted("ORD-1", 20);
        PayMetrics.noop().backlog(1, 2, 3);
    }
}
