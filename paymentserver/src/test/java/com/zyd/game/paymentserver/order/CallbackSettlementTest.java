package com.zyd.game.paymentserver.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.zyd.game.paymentserver.channel.CallbackNotification;

/** 结案规则：重复只发一次、金额不符拒绝、同键不同内容拒绝、未支付不推进。 */
class CallbackSettlementTest {

    private static final long NOW = 1_000L;

    private static PayOrder order(long amountCent, String items) {
        return new PayOrder("ORD-1", "T-1", 1001L, 18, "gem_pack_1", amountCent, "hmac", "INVENTORY", items,
                "digest-" + amountCent + "-" + items, "pay:ORD-1");
    }

    private static CallbackNotification paid(long amountCent) {
        return new CallbackNotification("ORD-1", "T-1", amountCent, 0L, true);
    }

    /** 用内存表模拟唯一键语义。 */
    private static final class InMemoryStore implements PayOrderStore {
        private Loaded row;

        @Override
        public InsertResult insertIfAbsent(PayOrder order, Long paidTimeMs, long nowMs) {
            if (row == null) {
                row = new Loaded(order.orderId(), order.thirdOrderId(), order.userId(), order.zoneId(),
                        order.productId(), order.amountCent(), order.channel(), order.deliverVia(),
                        order.itemsText(), order.payloadDigest(), order.deliverCommandId(),
                        PayOrderState.CREATED, 0, null, null, null, null, nowMs);
                return InsertResult.INSERTED;
            }
            boolean same = row.amountCent() == order.amountCent()
                    && row.payloadDigest().equals(order.payloadDigest())
                    && row.itemsText().equals(order.itemsText());
            return same ? InsertResult.DUPLICATE : InsertResult.CONFLICT;
        }

        @Override
        public Optional<Loaded> find(String orderId) {
            return row == null ? Optional.empty() : Optional.of(row);
        }

        @Override
        public Optional<Loaded> findByThirdOrderId(String thirdOrderId) {
            return find(thirdOrderId);
        }

        @Override
        public void markChannelAcked(String orderId, long nowMs) {
        }

        @Override
        public boolean claimForDelivery(String orderId, long nowMs) {
            return false;
        }

        @Override
        public boolean markDelivered(String orderId, String resultCode, long nowMs) {
            return false;
        }

        @Override
        public boolean markRejected(String orderId, String resultCode, String detail, long nowMs) {
            return false;
        }

        @Override
        public boolean markUnknown(String orderId, String resultCode, String detail, long nowMs) {
            return false;
        }

        @Override
        public java.util.List<Loaded> findDue(PayOrderState state, long dueBeforeMs, int limit) {
            return java.util.List.of();
        }

        @Override
        public long countByState(PayOrderState state) {
            return 0L;
        }
    }

    @Test
    void firstCallbackSettlesAndSecondIsDuplicate() {
        CallbackSettlement settlement = new CallbackSettlement(new InMemoryStore());

        assertEquals(CallbackSettlement.Result.ACCEPTED, settlement.settle(paid(600), order(600, "currency:1:60"), null, NOW));
        assertEquals(CallbackSettlement.Result.DUPLICATE, settlement.settle(paid(600), order(600, "currency:1:60"), null, NOW));
    }

    @Test
    void amountMismatchIsRejected() {
        CallbackSettlement settlement = new CallbackSettlement(new InMemoryStore());
        settlement.settle(paid(600), order(600, "currency:1:60"), null, NOW);

        assertEquals(CallbackSettlement.Result.BAD_AMOUNT, settlement.settle(paid(1), order(600, "currency:1:60"), null, NOW));
    }

    @Test
    void sameOrderDifferentContentIsConflict() {
        CallbackSettlement settlement = new CallbackSettlement(new InMemoryStore());
        settlement.settle(paid(600), order(600, "currency:1:60"), null, NOW);

        assertEquals(CallbackSettlement.Result.CONFLICT, settlement.settle(paid(600), order(600, "currency:1:999"), null, NOW));
    }

    @Test
    void notPaidDoesNotAdvance() {
        CallbackSettlement settlement = new CallbackSettlement(new InMemoryStore());
        CallbackNotification failed = new CallbackNotification("ORD-1", "T-1", 600, 0L, false);

        assertEquals(CallbackSettlement.Result.NOT_PAID, settlement.settle(failed, order(600, "currency:1:60"), null, NOW));
    }

    @Test
    void digestIsStableAndSensitiveToItems() {
        String a = CallbackSettlement.payloadDigest(order(600, "currency:1:60"));
        String b = CallbackSettlement.payloadDigest(order(600, "currency:1:60"));
        String c = CallbackSettlement.payloadDigest(order(600, "currency:1:61"));

        assertEquals(a, b);
        assertNotEquals(a, c);
        assertTrue(a.matches("[0-9a-f]{64}"));
    }
}
