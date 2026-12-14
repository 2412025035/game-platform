package com.zyd.game.paymentserver.order;

import com.zyd.game.paymentserver.channel.CallbackNotification;
import com.zyd.game.paymentserver.channel.CallbackDigests;
import com.zyd.game.paymentserver.deliver.PayDeliverClient;

/**
 * 回调的业务结案：把一个已验证签名的通知变成账本动作。
 *
 * <p><b>顺序纪律（不得颠倒）</b>：落账 → 回渠道 → 发货。
 * <ul>
 *   <li>先发货后落账：渠道以为成功，订单却没落库，发货记录也无处对账（资损）；</li>
 *   <li>先回渠道后落账：同一问题，且渠道不会再推。</li>
 * </ul>
 * 本类只做「落账 + 判重」，<b>不发货</b>：发货由 {@code DeliveryPump} 异步推进，
 * 因为发货要对端可用，而回渠道不能等它。
 *
 * <p><b>内容冻结</b>：发货内容来自订单行（建单时写入）。若回调里的金额与账本不一致，
 * 直接拒绝并不改订单 —— 渠道或攻击者都不能通过重推改掉「这笔钱买的是什么」。
 */
public final class CallbackSettlement {

    /** 结案结果（决定回渠道什么、记什么审计）。 */
    public enum Result {
        /** 新落账（订单 CREATED），应唤醒发货。 */
        ACCEPTED,
        /** 已存在且内容一致：回渠道成功，不重复发货。 */
        DUPLICATE,
        /** 已存在但内容不同：拒绝并告警。 */
        CONFLICT,
        /** 金额与账本不一致：拒绝并告警，不改订单。 */
        BAD_AMOUNT,
        /** 渠道声明未支付：记录，不推进订单，按渠道协议回成功避免无限重推。 */
        NOT_PAID
    }

    private final PayOrderStore orders;

    public CallbackSettlement(PayOrderStore orders) {
        this.orders = orders;
    }

    /**
     * 结案一次回调。
     *
     * @param notification 已验证签名的通知
     * @param order        由商品定义与订单号冻结出的订单内容（建单规则见规划 §5.1）
     * @param paidTimeMs   支付时刻（可为 {@code null}）
     * @param nowMs        当前时刻
     * @return 结案结果
     */
    public Result settle(CallbackNotification notification, PayOrder order, Long paidTimeMs, long nowMs) {
        if (!notification.paid()) {
            return Result.NOT_PAID;
        }
        // 同一订单号再次到达时，先看账本：金额/内容不一致必须拒绝，不能被 INSERT 撞键后当成重复。
        java.util.Optional<PayOrderStore.Loaded> existing = orders.find(order.orderId());
        if (existing.isPresent()) {
            PayOrderStore.Loaded row = existing.get();
            if (row.amountCent() != notification.amountCent()) {
                return Result.BAD_AMOUNT;
            }
            boolean same = row.payloadDigest().equals(order.payloadDigest())
                    && row.userId() == order.userId()
                    && row.itemsText().equals(order.itemsText());
            return same ? Result.DUPLICATE : Result.CONFLICT;
        }
        PayOrderStore.InsertResult inserted = orders.insertIfAbsent(order, paidTimeMs, nowMs);
        return switch (inserted) {
            case INSERTED -> Result.ACCEPTED;
            case DUPLICATE -> Result.DUPLICATE;
            case CONFLICT -> Result.CONFLICT;
        };
    }

    /**
     * 规范化发货载荷并算摘要。<b>下单与回调必须用同一个方法</b>，否则摘要不可比。
     *
     * <p>规范化：字段按固定顺序、以 {@code \n} 连接；不含原文里可能变化的空白。
     *
     * @return sha256 hex
     */
    public static String payloadDigest(PayOrder order) {
        return CallbackDigests.sha256Hex(String.join("\n",
                "orderId=" + order.orderId(),
                "userId=" + order.userId(),
                "zoneId=" + order.zoneId(),
                "productId=" + order.productId(),
                "amountCent=" + order.amountCent(),
                "channel=" + order.channel(),
                "deliverVia=" + order.deliverVia(),
                "items=" + order.itemsText()));
    }
}
