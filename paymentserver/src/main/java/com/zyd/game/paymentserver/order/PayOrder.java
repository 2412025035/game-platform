package com.zyd.game.paymentserver.order;

/**
 * 一笔支付订单（{@code pay_order} 一行的只读视图 + 状态迁移入参）。
 *
 * <p><b>为什么发货字段在建单时冻结</b>：{@code DeliverVia} / {@code ItemsText} / {@code PayloadDigest}
 * 一旦写入，就代表「这笔钱买的是什么」。重试时若允许改，同一订单可能先发物品、后改发邮件，
 * 或换一份更贵的内容，而判重只看 commandId 是发现不了的。
 *
 * @param orderId          我方订单号
 * @param thirdOrderId     渠道订单号
 * @param userId           收货用户
 * @param zoneId           区服
 * @param productId        商品
 * @param amountCent       金额（分）
 * @param channel          渠道
 * @param deliverVia       INVENTORY / MAIL
 * @param itemsText        规范化发货内容
 * @param payloadDigest    载荷摘要
 * @param deliverCommandId 发货命令身份（冻结）
 */
public record PayOrder(String orderId, String thirdOrderId, long userId, int zoneId, String productId,
                       long amountCent, String channel, String deliverVia, String itemsText,
                       String payloadDigest, String deliverCommandId) {
}
