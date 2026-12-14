package com.zyd.game.paymentserver.deliver;

import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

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
 * （{@code docs/payment-callback-plan.md} §9 已登记这一取舍）。
 */
public final class DeliveryWorker {

    /** 一轮最多推进多少单（防止一轮扫太久把回调线程饿死）。 */
    static final int BATCH = 50;

    private final PayOrderStore orders;
    private final PayDeliverClient client;

    /** 进程内串行：同一进程的定时器与回调唤醒可能同时来，锁让它们排队而不是互相打断。 */
    private final ReentrantLock running = new ReentrantLock();

    public DeliveryWorker(PayOrderStore orders, PayDeliverClient client) {
        this.orders = orders;
        this.client = client;
    }

    /**
     * 推进一轮：先扫 {@code CREATED} 与 {@code UNKNOWN} 中已到期的订单。
     *
     * @param nowMs 当前时刻（退避判断）
     * @param backoffDueMs 只处理 {@code LastRetryTimeMs <= backoffDueMs} 的订单
     * @return 本轮尝试的订单数
     */
    public int runOnce(long nowMs, long backoffDueMs) {
        if (!running.tryLock()) {
            return 0;
        }
        try {
            int attempted = 0;
            attempted += pump(orders.findDue(com.zyd.game.paymentserver.order.PayOrderState.CREATED, backoffDueMs,
                    BATCH), nowMs);
            attempted += pump(orders.findDue(com.zyd.game.paymentserver.order.PayOrderState.UNKNOWN, backoffDueMs,
                    BATCH), nowMs);
            return attempted;
        } finally {
            running.unlock();
        }
    }

    private int pump(List<PayOrderStore.Loaded> due, long nowMs) {
        int attempted = 0;
        for (PayOrderStore.Loaded row : due) {
            if (!orders.claimForDelivery(row.orderId(), nowMs)) {
                // 别人已经推进（另一个实例 / 回调线程）：本轮跳过。
                continue;
            }
            attempted++;
            PayDeliverRequest request = new PayDeliverRequest(row.deliverCommandId(), row.orderId(), row.userId(),
                    row.zoneId(), row.productId(), row.amountCent(), row.channel(), 0L, row.itemsText(),
                    row.payloadDigest());
            PayDeliverReply reply;
            try {
                reply = client.deliver(request);
            } catch (RuntimeException e) {
                // 端口约定不抛，但实现出错时也必须落到 UNKNOWN，而不是让订单卡在 DELIVERING。
                orders.markUnknown(row.orderId(), "CLIENT_ERROR", String.valueOf(e), nowMs);
                continue;
            }
            switch (reply.outcome()) {
                case PayDeliverReply.OUTCOME_COMMITTED -> orders.markDelivered(row.orderId(), reply.resultCode(),
                        nowMs);
                case PayDeliverReply.OUTCOME_REJECTED -> orders.markRejected(row.orderId(), reply.resultCode(),
                        reply.message(), nowMs);
                default -> orders.markUnknown(row.orderId(), reply.resultCode(), reply.message(), nowMs);
            }
        }
        return attempted;
    }
}
