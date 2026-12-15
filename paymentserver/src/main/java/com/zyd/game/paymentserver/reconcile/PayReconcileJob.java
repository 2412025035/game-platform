package com.zyd.game.paymentserver.reconcile;

import org.springframework.scheduling.annotation.Scheduled;

import com.zyd.game.paymentserver.PayProperties;
import com.zyd.game.paymentserver.deliver.DeliveryWorker;
import com.zyd.game.paymentserver.deliver.PayMetrics;
import com.zyd.game.paymentserver.order.PayOrderState;
import com.zyd.game.paymentserver.order.PayOrderStore;

/**
 * 对账任务：定时推进未定案的订单，并刷新积压指标。
 *
 * <p><b>为什么需要它</b>：回调只保证「订单已落账」。发货可能因为游戏服不可用、应答丢失而停在
 * {@code CREATED}/{@code UNKNOWN}。没有人推进的话，钱收了、货没发。
 *
 * <p><b>退避</b>：逐单判断在 {@link DeliveryWorker} 里（{@code base × 2^(n-1)}，有上限）；
 * 超过 {@code maxAttempts} 的订单不再自动重试（转人工），状态不变、只堆 {@code RetryCount}，
 * 这样排障时能看出「系统试过多少次」。
 *
 * <p><b>为什么不换 commandId</b>：对端按 commandId 判重，换 id 等于允许重复发货。
 * 重投同一个 id，对端要么真正发货、要么返回幂等命中。
 *
 * <p><b>指标刷新也在这里</b>：积压数每轮查一次库，代价是一次 {@code COUNT}，
 * 换来的是「不降的积压」能被告警而不是靠人盯日志。
 */
public final class PayReconcileJob {

    private final DeliveryWorker worker;
    private final PayOrderStore orders;
    private final PayMetrics metrics;
    private final PayProperties.Reconcile config;

    public PayReconcileJob(DeliveryWorker worker, PayOrderStore orders, PayMetrics metrics,
                           PayProperties.Reconcile config) {
        this.worker = worker;
        this.orders = orders;
        this.metrics = metrics == null ? PayMetrics.noop() : metrics;
        this.config = config;
    }

    /** 定时入口（间隔来自配置；由 {@code PayConfig} 的 {@code @EnableScheduling} 驱动）。 */
    @Scheduled(fixedDelayString = "${pay.reconcile.intervalMs:60000}")
    public void tick() {
        if (!config.enabled()) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        worker.runOnce(nowMs);
        metrics.backlog(orders.countByState(PayOrderState.CREATED),
                orders.countByState(PayOrderState.UNKNOWN),
                orders.countByState(PayOrderState.REJECTED));
    }
}
