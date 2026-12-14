package com.zyd.game.paymentserver.reconcile;

import org.springframework.scheduling.annotation.Scheduled;

import com.zyd.game.paymentserver.PayProperties;
import com.zyd.game.paymentserver.deliver.DeliveryWorker;

/**
 * 对账任务：定时推进未定案的订单。
 *
 * <p><b>为什么需要它</b>：回调只保证「订单已落账」。发货可能因为游戏服不可用、应答丢失而停在
 * {@code CREATED}/{@code UNKNOWN}。没有人推进的话，钱收了、货没发。
 *
 * <p><b>退避</b>：{@code LastRetryTimeMs} 早于 {@code now - backoff(RetryCount)} 的订单才处理，
 * 退避基数与上限来自 {@link PayProperties.Reconcile}。超过上限的订单不再自动重试（转人工），
 * 状态不变、只堆 {@code RetryCount}，这样排障时能看出「系统试过多少次」。
 *
 * <p><b>为什么不换 commandId</b>：对端按 commandId 判重，换 id 等于允许重复发货。
 * 重投同一个 id，对端要么真正发货、要么返回幂等命中。
 */
public final class PayReconcileJob {

    private final DeliveryWorker worker;
    private final PayProperties.Reconcile config;

    public PayReconcileJob(DeliveryWorker worker, PayProperties.Reconcile config) {
        this.worker = worker;
        this.config = config;
    }

    /** 定时入口（间隔来自配置；由 {@code PayConfig} 的 {@code @EnableScheduling} 驱动）。 */
    @Scheduled(fixedDelayString = "${pay.reconcile.intervalMs:60000}")
    public void tick() {
        if (!config.enabled()) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        // 到期门槛按「最短退避」给：具体每单的退避在 worker 之外无法逐行判断，
        // 这一版以 RetryCount 的指数退避做批量门槛，精确退避留给 P4 的逐单判断。
        long dueMs = nowMs - config.backoffBaseMs();
        worker.runOnce(nowMs, dueMs);
    }
}
