package com.zyd.game.paymentserver.deliver;

import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.paymentserver.PayProperties;
import com.zyd.game.paymentserver.order.PayOrderState;
import com.zyd.game.paymentserver.order.PayOrderStore;
import com.zyd.game.rpc.userpay.PayDeliverReply;
import com.zyd.game.rpc.userpay.PayDeliverRequest;

/**
 * 把 {@code pay_order} 里待发货的订单推进到定案。
 *
 * <p><b>并发安全靠条件 UPDATE，不靠本进程的锁</b>：{@link PayOrderStore#claimForDelivery}
 * 是 {@code CREATED/UNKNOWN → DELIVERING} 的 CAS，只有一个 worker 能拿到。多实例部署时
 * 进程内锁挡不住别的实例，CAS 才挡得住。
 *
 * <p><b>三态处置</b>：
 * <ul>
 *   <li>{@code COMMITTED} → {@code DELIVERED}（归档）；</li>
 *   <li>{@code REJECTED} → {@code REJECTED}（告警，不自动重试）；</li>
 *   <li>{@code UNKNOWN} → {@code UNKNOWN}（对账稍后按原 commandId 重查）。</li>
 * </ul>
 *
 * <p><b>为什么不在应答丢失时直接重投</b>：重投会并发出两条同 id 命令；
 * 虽然对端判重能挡住，但「先查后发」更省且结果更可解释（{@code UNKNOWN} 的订单先查询权威结果）。
 * 当前对端没有单独的查询操作，所以第一版用「原 id 重投」：对端判重保证只发一次货
 * （{@code archive/plans/done/payment-callback-plan.md} §9 已登记这一取舍）。
 *
 * <p><b>逐单退避</b>：第 {@code n} 次重试前至少等 {@code base × 2^(n-1)}（有上限）。
 * 达到 {@code maxAttempts} 的订单不再自动投递，只留在 {@code UNKNOWN} 等人工，
 * 指标 {@code pay_deliver_attempts_exhausted} 会把它计数出来。
 *
 * <p><b>指标</b>：投递结论与转人工都由 {@link PayMetrics} 记录，对账大板据此告警。
 */
public final class DeliveryWorker {

    /** 一轮最多推进多少单（防止一轮扫太久把回调线程饿死）。 */
    static final int BATCH = 50;

    /** 单次退避的上限：重试次数再多，两次尝试之间也不会超过一天。 */
    static final long MAX_BACKOFF_MS = 24L * 60 * 60 * 1000;

    private final PayOrderStore orders;
    private final PayDeliverClient client;
    private final PayMetrics metrics;
    private final PayProperties.Reconcile config;

    /** 进程内串行：同一进程的定时器与回调唤醒可能同时来，锁让它们排队而不是互相打断。 */
    private final ReentrantLock running = new ReentrantLock();

    public DeliveryWorker(PayOrderStore orders, PayDeliverClient client, PayMetrics metrics,
                          PayProperties.Reconcile config) {
        this.orders = orders;
        this.client = client;
        this.metrics = metrics == null ? PayMetrics.noop() : metrics;
        this.config = config == null ? PayProperties.Reconcile.defaults() : config;
    }

    /**
     * 推进一轮：先扫 {@code CREATED} 与 {@code UNKNOWN}。
     *
     * <p>只取「最老的一小批」再在本地按每单自己的退避过滤：批量门槛用最短退避，
     * 精确判断在这里逐单做。
     *
     * @param nowMs 当前时刻（退避判断）
     * @return 本轮尝试的订单数
     */
    public int runOnce(long nowMs) {
        if (!running.tryLock()) {
            return 0;
        }
        try {
            long dueBeforeMs = nowMs - config.backoffBaseMs();
            int attempted = 0;
            attempted += pump(orders.findDue(PayOrderState.CREATED, dueBeforeMs, BATCH), nowMs);
            attempted += pump(orders.findDue(PayOrderState.UNKNOWN, dueBeforeMs, BATCH), nowMs);
            return attempted;
        } finally {
            running.unlock();
        }
    }

    private int pump(List<PayOrderStore.Loaded> due, long nowMs) {
        int attempted = 0;
        for (PayOrderStore.Loaded row : due) {
            if (row.retryCount() > 0 && !backoffElapsed(row, nowMs)) {
                continue;
            }
            if (row.retryCount() >= config.maxAttempts()) {
                // 自动重试已用尽：状态不变（仍是 UNKNOWN，可人工重投），只把它计出来告警。
                metrics.deliverExhausted(row.orderId(), row.retryCount());
                continue;
            }
            if (!orders.claimForDelivery(row.orderId(), nowMs)) {
                // 别人已经推进（另一个实例 / 回调线程）：本轮跳过。
                continue;
            }
            attempted++;
            PayDeliverRequest request = new PayDeliverRequest(row.deliverCommandId(), row.orderId(), row.userId(),
                    row.zoneId(), row.productId(), row.amountCent(), row.channel(), 0L, row.deliverVia(),
                    row.itemsText(), row.payloadDigest());
            PayDeliverReply reply;
            try {
                reply = client.deliver(request);
            } catch (RuntimeException e) {
                // 端口约定不抛，但实现出错时也必须落到 UNKNOWN，而不是让订单卡在 DELIVERING。
                orders.markUnknown(row.orderId(), "CLIENT_ERROR", String.valueOf(e), nowMs);
                metrics.delivered(PayDeliverReply.OUTCOME_UNKNOWN, "CLIENT_ERROR");
                continue;
            }
            switch (reply.outcome()) {
                case PayDeliverReply.OUTCOME_COMMITTED -> orders.markDelivered(row.orderId(), reply.resultCode(),
                        nowMs);
                case PayDeliverReply.OUTCOME_REJECTED -> orders.markRejected(row.orderId(), reply.resultCode(),
                        reply.message(), nowMs);
                default -> orders.markUnknown(row.orderId(), reply.resultCode(), reply.message(), nowMs);
            }
            metrics.delivered(reply.outcome(), reply.resultCode());
        }
        return attempted;
    }

    /** 第 {@code n} 次重试（{@code RetryCount = n}）是否已过 {@code base × 2^(n-1)}。 */
    private boolean backoffElapsed(PayOrderStore.Loaded row, long nowMs) {
        Long lastRetryMs = row.lastRetryTimeMs();
        if (lastRetryMs == null) {
            return true;
        }
        int exponent = Math.min(Math.max(row.retryCount() - 1, 0), 20);
        long waitMs = Math.min(config.backoffBaseMs() << exponent, MAX_BACKOFF_MS);
        return nowMs - lastRetryMs >= waitMs;
    }
}
