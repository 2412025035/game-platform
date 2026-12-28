/**
 * 支付发货的跨进程契约（{@code user.pay.*}）。
 *
 * <h2>为什么支付要单独一个前缀</h2>
 *
 * 支付是「钱换资产」：它的失败处置（对账、退款、人工）与普通发放不同，授权对象也不同
 * （回调进程只应该能调支付，而不是任意 {@code user.item.grant}）。独立前缀让「谁能调什么」
 * 可以按前缀粗粒度授权。
 *
 * <h2>职责边界</h2>
 *
 * <ul>
 *   <li>支付进程（{@code paymentserver}）：验签、落订单账本、投递、对账。它<b>不</b>改玩家资产；</li>
 *   <li>用户所有者（{@code mainserver}）：在本契约上执行真正的发货，在用户 lane 上串行。</li>
 * </ul>
 *
 * <h2>命令身份</h2>
 *
 * {@code commandId} 必须绑定订单（{@code pay:<orderId>} 或 {@code pay:<orderId>:<步骤>}），
 * 由 {@link com.zyd.game.rpc.userpay.PayDeliverRequest} 在构造期强制。
 * 重试<b>必须</b>复用同一个身份；换 id 等于允许重复发货。
 *
 * <p>规划见 {@code archive/plans/done/payment-callback-plan.md}。
 */
package com.zyd.game.rpc.userpay;
