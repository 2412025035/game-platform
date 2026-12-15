/**
 * 支付发货的入站执行（{@code user.pay.deliver}）。
 *
 * <p><b>职责边界</b>：
 * <ul>
 *   <li>本包只做「按订单内容把资产交给玩家」：库存走 {@code UserItemService.grant}，
 *       邮件走邮箱投递；</li>
 *   <li>支付是否成立、订单状态机、渠道对账全部在支付入口（{@code paymentserver}）的
 *       {@code pay_order} 里，本包不改它；</li>
 *   <li>命令身份由支付入口按订单冻结（{@code pay:<orderId>}），本包只校验与判重，
 *       <b>不生成</b>身份。</li>
 * </ul>
 *
 * <p>契约在 {@code server-rpc} 的 {@code com.zyd.game.rpc.userpay}；登记在 {@code PeerExtension}。
 */
package com.zyd.game.gameserver.user.pay;
