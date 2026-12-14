package com.zyd.game.rpc.userpay;

import com.zyd.game.rpc.peer.contract.PeerContract;

/**
 * <b>支付发货契约</b>：{@code user.pay.deliver}。
 *
 * <p>支付进程只负责「验签 → 落账 → 投递」，真正改玩家资产的是用户所有者（{@code mainserver}）。
 * 这条契约就是两者之间唯一的写入口：它带完整载荷与命令身份，接收方在用户 lane 上串行执行。
 *
 * <p><b>为什么单独一个前缀 {@code user.pay}</b>：与 {@code user.item} / {@code user.mail} 分开，
 * 授权、限流与审计可以按前缀做；支付失败的处置（对账、退款、人工）也与普通发放不同。
 */
@PeerContract("user.pay")
public interface UserPayContract {

    /**
     * 为一笔已支付的订单发货。
     *
     * @return 三态结论；同一 {@code commandId} 重复投递返回 {@code COMMITTED + DUPLICATE}（正常结果）
     */
    PayDeliverReply deliver(PayDeliverRequest request);
}
