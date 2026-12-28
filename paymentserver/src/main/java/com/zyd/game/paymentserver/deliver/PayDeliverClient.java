package com.zyd.game.paymentserver.deliver;

import com.zyd.game.rpc.userpay.PayDeliverReply;
import com.zyd.game.rpc.userpay.PayDeliverRequest;

/**
 * 向用户所有者投递发货命令的唯一端口。
 *
 * <p><b>三态语义</b>（与 {@code archive/plans/done/reliable-delivery-design-2026-11-24.md} §2 一致）：
 * <ul>
 *   <li>{@code COMMITTED}：已定案，游戏服返回发货成功或幂等重放（在线库存为内存口径，不代表已刷库）→ 订单归档；</li>
 *   <li>{@code REJECTED}：已定案，确定没执行 → 告警，人工处理，不自动重试；</li>
 *   <li>{@code UNKNOWN}：没拿到结论（超时/连不上） → 订单停在 {@code UNKNOWN}，
 *       由对账按<b>原 commandId</b> 重查，绝不换 id 重发。</li>
 * </ul>
 *
 * <p>实现不得吞掉「未定案」把它写成 {@code REJECTED}：那会让一笔可能已经发货的订单被当成失败。
 */
public interface PayDeliverClient {

    /**
     * 投递一次。
     *
     * @param request 冻结的订单内容
     * @return 三态结论；传输故障也必须折成 {@code UNKNOWN}，而不是抛出
     */
    PayDeliverReply deliver(PayDeliverRequest request);
}
