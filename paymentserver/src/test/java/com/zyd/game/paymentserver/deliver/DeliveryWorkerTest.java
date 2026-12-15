package com.zyd.game.paymentserver.deliver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.zyd.game.paymentserver.PayProperties;
import com.zyd.game.paymentserver.channel.CallbackNotification;
import com.zyd.game.paymentserver.order.CallbackSettlement;
import com.zyd.game.paymentserver.order.PayOrder;
import com.zyd.game.paymentserver.order.PayOrderState;
import com.zyd.game.paymentserver.order.PayOrderStore;
import com.zyd.game.rpc.userpay.PayDeliverReply;
import com.zyd.game.rpc.userpay.PayDeliverRequest;

/**
 * 端到端闭环（库用内存假实现，真实 SQL 由 {@code JdbcPayOrderStoreDbTest} 覆盖）：
 * 回调结案 → 落账 → 发货 → 订单定案；以及两条最贵的边界：
 * <ul>
 *   <li><b>成功但应答丢失</b>：订单停在 {@code UNKNOWN}，重投同一个 commandId 时对端判重，
 *       订单最终 {@code DELIVERED}，资产只有一份；</li>
 *   <li><b>明确拒绝</b>：订单 {@code REJECTED}，不再自动重试。</li>
 * </ul>
 */
public class DeliveryWorkerTest {

    /** 与 JdbcPayOrderStore 同语义的最小内存实现（只实现本用例用到的 CAS 迁移）。 */
    private static final class FakeOrders implements PayOrderStore {

        private final Map<String, Row> rows = new LinkedHashMap<>();

        private static final class Row {
            PayOrder order;
            PayOrderState state = PayOrderState.CREATED;
            int retryCount;
            Long lastRetryTimeMs;
            String resultCode;
        }

        @Override
        public InsertResult insertIfAbsent(PayOrder order, Long paidTimeMs, long nowMs) {
            if (rows.containsKey(order.orderId())) {
                return InsertResult.DUPLICATE;
            }
            Row row = new Row();
            row.order = order;
            rows.put(order.orderId(), row);
            return InsertResult.INSERTED;
        }

        @Override
        public Optional<Loaded> find(String orderId) {
            Row row = rows.get(orderId);
            return row == null ? Optional.empty() : Optional.of(loaded(orderId, row));
        }

        @Override
        public Optional<Loaded> findByThirdOrderId(String thirdOrderId) {
            return Optional.empty();
        }

        @Override
        public void markChannelAcked(String orderId, long nowMs) {
        }

        @Override
        public boolean claimForDelivery(String orderId, long nowMs) {
            Row row = rows.get(orderId);
            if (row == null || (row.state != PayOrderState.CREATED && row.state != PayOrderState.UNKNOWN)) {
                return false;
            }
            row.state = PayOrderState.DELIVERING;
            row.lastRetryTimeMs = nowMs;
            row.retryCount++;
            return true;
        }

        @Override
        public boolean markDelivered(String orderId, String resultCode, long nowMs) {
            Row row = rows.get(orderId);
            if (row == null || row.state != PayOrderState.DELIVERING) {
                return false;
            }
            row.state = PayOrderState.DELIVERED;
            row.resultCode = resultCode;
            return true;
        }

        @Override
        public boolean markRejected(String orderId, String resultCode, String detail, long nowMs) {
            Row row = rows.get(orderId);
            if (row == null || row.state != PayOrderState.DELIVERING) {
                return false;
            }
            row.state = PayOrderState.REJECTED;
            row.resultCode = resultCode;
            return true;
        }

        @Override
        public boolean markUnknown(String orderId, String resultCode, String detail, long nowMs) {
            Row row = rows.get(orderId);
            if (row == null || row.state != PayOrderState.DELIVERING) {
                return false;
            }
            row.state = PayOrderState.UNKNOWN;
            row.resultCode = resultCode;
            return true;
        }

        @Override
        public List<Loaded> findDue(PayOrderState state, long dueBeforeMs, int limit) {
            List<Loaded> due = new ArrayList<>();
            rows.forEach((orderId, row) -> {
                if (row.state == state && due.size() < limit
                        && (row.lastRetryTimeMs == null || row.lastRetryTimeMs <= dueBeforeMs)) {
                    due.add(loaded(orderId, row));
                }
            });
            return due;
        }

        @Override
        public long countByState(PayOrderState state) {
            return rows.values().stream().filter(row -> row.state == state).count();
        }

        PayOrderState stateOf(String orderId) {
            return rows.get(orderId).state;
        }

        int retryCountOf(String orderId) {
            return rows.get(orderId).retryCount;
        }

        private static Loaded loaded(String orderId, Row row) {
            PayOrder order = row.order;
            return new Loaded(orderId, order.thirdOrderId(), order.userId(), order.zoneId(), order.productId(),
                    order.amountCent(), order.channel(), order.deliverVia(), order.itemsText(),
                    order.payloadDigest(), order.deliverCommandId(), row.state, row.retryCount,
                    row.lastRetryTimeMs, row.resultCode, "", null, 0L);
        }
    }

    /** 假游戏服：按 commandId 判重，记录真正执行过的命令。 */
    private static final class FakePeer implements PayDeliverClient {

        private final Map<String, PayDeliverReply> decided = new LinkedHashMap<>();

        private final List<String> executions = new ArrayList<>();

        PayDeliverReply next;

        /** 每次都回 UNKNOWN 且不留判重记录：模拟对端一直不可达。 */
        boolean alwaysUnknown;

        @Override
        public PayDeliverReply deliver(PayDeliverRequest request) {
            if (alwaysUnknown) {
                return new PayDeliverReply(request.commandId(), PayDeliverReply.OUTCOME_UNKNOWN, "TRANSPORT", "");
            }
            PayDeliverReply decidedReply = decided.get(request.commandId());
            if (decidedReply != null) {
                return new PayDeliverReply(request.commandId(), decidedReply.outcome(), "DUPLICATE", "");
            }
            PayDeliverReply reply = next == null
                    ? new PayDeliverReply(request.commandId(), PayDeliverReply.OUTCOME_COMMITTED, "OK", "")
                    : next;
            if (!PayDeliverReply.OUTCOME_REJECTED.equals(reply.outcome())) {
                // 只要不是明确拒绝，对端就真的执行了（哪怕应答丢失、调用方只看到 UNKNOWN）。
                executions.add(request.commandId());
                decided.put(request.commandId(),
                        new PayDeliverReply(request.commandId(), PayDeliverReply.OUTCOME_COMMITTED, "OK", ""));
            }
            return reply;
        }
    }

    private static final PayOrder ORDER = new PayOrder("ORD-1", "THIRD-1", 1001L, 18, "gem_pack_1",
            600L, "alipay", "INVENTORY", "currency:1:60", "a".repeat(64), "pay:ORD-1");

    private static final CallbackNotification PAID = new CallbackNotification("ORD-1", "THIRD-1", 600L,
            1_766_000_000_000L, true);

    private final FakeOrders orders = new FakeOrders();

    private final FakePeer peer = new FakePeer();

    private final CallbackSettlement settlement = new CallbackSettlement(orders);

    private static DeliveryWorker worker(PayOrderStore orders, PayDeliverClient peer) {
        return new DeliveryWorker(orders, peer, PayMetrics.noop(), PayProperties.Reconcile.defaults());
    }

    @Test
    public void callbackSettlesThenWorkerDeliversAndOrderIsDone() {
        assertEquals(CallbackSettlement.Result.ACCEPTED, settlement.settle(PAID, ORDER, PAID.paidTimeMs(), 1_000L));
        assertEquals(PayOrderState.CREATED, orders.stateOf("ORD-1"));

        worker(orders, peer).runOnce(1_000L);

        assertEquals(PayOrderState.DELIVERED, orders.stateOf("ORD-1"));
        assertEquals(List.of("pay:ORD-1"), peer.executions);
    }

    @Test
    public void duplicateCallbackDoesNotInsertTwice() {
        settlement.settle(PAID, ORDER, PAID.paidTimeMs(), 1_000L);
        assertEquals(CallbackSettlement.Result.DUPLICATE,
                settlement.settle(PAID, ORDER, PAID.paidTimeMs(), 2_000L));
        assertEquals(1L, orders.countByState(PayOrderState.CREATED));
    }

    @Test
    public void successWithLostReplyIsRetriedWithSameIdAndDeliversOnce() {
        settlement.settle(PAID, ORDER, PAID.paidTimeMs(), 1_000L);
        // 第一次：对端实际发了货，但应答在路上丢了（调用方只看到 UNKNOWN）。
        peer.next = new PayDeliverReply("pay:ORD-1", PayDeliverReply.OUTCOME_UNKNOWN, "TIMEOUT", "");
        worker(orders, peer).runOnce(1_000L);
        assertEquals(PayOrderState.UNKNOWN, orders.stateOf("ORD-1"));

        // 对端其实已经执行过：下一次同 id 重投只会得到幂等命中。
        peer.next = null;
        long later = 1_000L + PayProperties.Reconcile.defaults().backoffBaseMs() + 1;
        worker(orders, peer).runOnce(later);

        assertEquals(PayOrderState.DELIVERED, orders.stateOf("ORD-1"));
        assertEquals(1, peer.executions.size(), "换 id 重发会让同一笔支付发两次货");
        assertEquals("pay:ORD-1", peer.executions.get(0));
    }

    @Test
    public void rejectedDeliveryIsTerminalAndNotRetried() {
        settlement.settle(PAID, ORDER, PAID.paidTimeMs(), 1_000L);
        peer.next = new PayDeliverReply("pay:ORD-1", PayDeliverReply.OUTCOME_REJECTED,
                "DEFINE_NOT_EXIST", "物品定义不存在");

        worker(orders, peer).runOnce(1_000L);
        assertEquals(PayOrderState.REJECTED, orders.stateOf("ORD-1"));

        int retriesBefore = orders.retryCountOf("ORD-1");
        worker(orders, peer).runOnce(10_000_000L);
        assertEquals(retriesBefore, orders.retryCountOf("ORD-1"), "REJECTED 是终态，对账不该再碰它");
        assertTrue(peer.executions.isEmpty());
    }

    @Test
    public void backoffHoldsUntilThePerOrderDelayElapses() {
        settlement.settle(PAID, ORDER, PAID.paidTimeMs(), 1_000L);
        peer.next = new PayDeliverReply("pay:ORD-1", PayDeliverReply.OUTCOME_UNKNOWN, "TRANSPORT", "");
        DeliveryWorker worker = worker(orders, peer);
        worker.runOnce(1_000L);
        int retriesAfterFirst = orders.retryCountOf("ORD-1");

        // 退避基数还没过：不该再投。
        worker.runOnce(1_000L + 1);
        assertEquals(retriesAfterFirst, orders.retryCountOf("ORD-1"));

        // 过了退避：再投一次。
        worker.runOnce(1_000L + PayProperties.Reconcile.defaults().backoffBaseMs() + 1);
        assertEquals(retriesAfterFirst + 1, orders.retryCountOf("ORD-1"));
    }

    @Test
    public void exhaustedOrderStopsRetryingAndWaitsForHuman() {
        PayProperties.Reconcile twoAttempts = new PayProperties.Reconcile(true, 60_000, 1L, 2);
        DeliveryWorker worker = new DeliveryWorker(orders, peer, PayMetrics.noop(), twoAttempts);
        settlement.settle(PAID, ORDER, PAID.paidTimeMs(), 1_000L);
        peer.alwaysUnknown = true;

        long now = 1_000L;
        for (int i = 0; i < 5; i++) {
            worker.runOnce(now);
            now += 10_000L;
        }

        assertEquals(2, orders.retryCountOf("ORD-1"), "两次之后不再自动重试");
        assertEquals(PayOrderState.UNKNOWN, orders.stateOf("ORD-1"), "状态保持 UNKNOWN，可人工重投");
        assertFalse(orders.stateOf("ORD-1").isTerminal());
    }
}
