package com.zyd.game.paymentserver.channel;

/**
 * 验签通过后的回调内容（渠道无关的规范形态）。
 *
 * <p><b>为什么只保留规范字段，不留原文</b>：原文含签名与渠道凭据片段，落库/日志都会扩散敏感数据
 * （见 {@code archive/plans/done/payment-callback-plan.md} §10）。需要复现时由渠道凭 {@code thirdOrderId} 重查。
 *
 * @param orderId      我方订单号（渠道带回）
 * @param thirdOrderId 渠道订单号
 * @param amountCent   渠道声明的支付金额（分）；与账本不一致必须拒绝
 * @param paidTimeMs   渠道给出的支付时刻；{@code 0} = 未给
 * @param paid         渠道是否声明「支付成功」（非成功的通知也要记录，但不推进订单）
 */
public record CallbackNotification(String orderId, String thirdOrderId, long amountCent, long paidTimeMs,
                                   boolean paid) {
}
