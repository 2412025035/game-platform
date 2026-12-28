package com.zyd.game.paymentserver.order;

/**
 * 订单状态（{@code pay_order.State}）。
 *
 * <p><b>为什么是字符串而不是枚举序号落库</b>：序号会随枚举重排静默改变含义。
 *
 * <p><b>迁移只能由条件 UPDATE 完成</b>（见 {@code archive/plans/done/payment-callback-plan.md} §5.3）：
 * 读后写会让两个 worker 同时推进同一订单。
 */
public enum PayOrderState {

    /** 已落账，未发货。 */
    CREATED,

    /** 已投递，等待应答（带租约，超时转 {@link #UNKNOWN}）。 */
    DELIVERING,

    /** 发货已被游戏服成功定案（含幂等重放；在线库存为内存口径，不代表已刷库）。终态。 */
    DELIVERED,

    /** 发货被明确拒绝。终态，需人工处理，不自动重试。 */
    REJECTED,

    /** 超时 / 断连，结果未确认：必须按原 commandId 重查，不换 id 重发。 */
    UNKNOWN,

    /** 补偿中（退款 / 反向命令）。只由人工或对账任务推进。 */
    REFUNDING,

    /** 已补偿。终态。 */
    REFUNDED;

    /** 是否需要后台继续推进（对账扫描的口径）。 */
    public boolean needsFollowUp() {
        return this == CREATED || this == UNKNOWN;
    }

    /** 是否是终态（不再自动推进）。 */
    public boolean isTerminal() {
        return this == DELIVERED || this == REJECTED || this == REFUNDED;
    }
}
