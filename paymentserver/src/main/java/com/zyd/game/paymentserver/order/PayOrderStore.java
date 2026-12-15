package com.zyd.game.paymentserver.order;

import java.util.Optional;

/**
 * 订单账本的写入口（{@code pay_order}）。
 *
 * <p><b>幂等由存储保证</b>：{@link #insertIfAbsent} 以唯一键判重，重复推送返回
 * {@link InsertResult#DUPLICATE}（正常结果），调用方据此回渠道成功而不重复发货。
 * 不做「先查后插」：并发重复推送时两者都会查到「不存在」。
 */
public interface PayOrderStore {

    /** 插入结果：新落账 / 已存在 / 订单号相同但内容不同（必须拒绝）。 */
    enum InsertResult {
        INSERTED,
        DUPLICATE,
        CONFLICT
    }

    /**
     * 落账一单（INSERT IGNORE 语义 + 内容比对）。
     *
     * <p>{@code OrderId} 已存在时：
     * <ul>
     *   <li>{@code ThirdOrderId} / {@code PayloadDigest} / {@code AmountCent} 与已存一致 → {@link InsertResult#DUPLICATE}；</li>
     *   <li>任一不同 → {@link InsertResult#CONFLICT}（篡改或渠道侧异常，不改已有行）。</li>
     * </ul>
     *
     * @param order        冻结后的订单内容
     * @param paidTimeMs   支付时刻（渠道未给时为 {@code null}）
     * @param nowMs        落账时刻
     * @return 插入结果
     */
    InsertResult insertIfAbsent(PayOrder order, Long paidTimeMs, long nowMs);

    /** 按订单号读一单。 */
    Optional<Loaded> find(String orderId);

    /** 按渠道订单号读一单（渠道重推时可能只带 ThirdOrderId）。 */
    Optional<Loaded> findByThirdOrderId(String thirdOrderId);

    /** 记下「已回渠道成功」的时刻（幂等：只在为空时写）。 */
    void markChannelAcked(String orderId, long nowMs);

    /**
     * 领取发货权：{@code CREATED/UNKNOWN → DELIVERING}。
     *
     * @return {@code true} = 本调用拿到了这一轮的发货权；{@code false} = 别人已推进或已是终态
     */
    boolean claimForDelivery(String orderId, long nowMs);

    /**
     * 定案：{@code DELIVERING → DELIVERED}。
     *
     * @return {@code true} = 本次完成了迁移
     */
    boolean markDelivered(String orderId, String resultCode, long nowMs);

    /**
     * 定案：{@code DELIVERING → REJECTED}（明确拒绝，附原因）。
     */
    boolean markRejected(String orderId, String resultCode, String detail, long nowMs);

    /**
     * 未定案：{@code DELIVERING → UNKNOWN}（超时/断连）。
     *
     * @param resultCode 调用方记录的结论码（例如 {@code TIMEOUT}）
     */
    boolean markUnknown(String orderId, String resultCode, String detail, long nowMs);

    /** 对账用：按状态与退避条件取一批待推进订单（按 LastRetryTimeMs 升序）。 */
    java.util.List<Loaded> findDue(PayOrderState state, long dueBeforeMs, int limit);

    /** 指标用：某状态当前的订单数（对账大板按它画积压）。 */
    long countByState(PayOrderState state);

    /** 一行订单的完整读模型（对账与排障都需要看到状态与结果）。 */
    record Loaded(String orderId, String thirdOrderId, long userId, int zoneId, String productId,
                  long amountCent, String channel, String deliverVia, String itemsText, String payloadDigest,
                  String deliverCommandId, PayOrderState state, int retryCount, Long lastRetryTimeMs,
                  String resultCode, String resultDetail, Long channelAckAtMs, long createdAtMs) {

        /** 转成投递用的冻结内容。 */
        public PayOrder toPayOrder() {
            return new PayOrder(orderId, thirdOrderId, userId, zoneId, productId, amountCent, channel,
                    deliverVia, itemsText, payloadDigest, deliverCommandId);
        }
    }
}
