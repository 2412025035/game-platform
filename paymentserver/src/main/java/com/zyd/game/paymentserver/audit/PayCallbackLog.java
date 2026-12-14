package com.zyd.game.paymentserver.audit;

/**
 * 一次回调的审计结论（{@code pay_callback_log} 一行）。
 *
 * <p><b>为什么失败的回调也记</b>：连续 {@code BAD_SIGN} 是伪造或密钥配错的信号，
 * 只记成功会把它丢掉。
 *
 * @param channel      渠道
 * @param orderId      解析出的订单号；解析失败为 {@code null}
 * @param thirdOrderId 渠道订单号
 * @param signOk       验签是否通过
 * @param outcome      机器可读结论
 * @param bodyDigest   原始报文 sha256 hex（原文不存）
 * @param clientIp     对端地址
 * @param receivedAtMs 收到时刻
 */
public record PayCallbackLog(String channel, String orderId, String thirdOrderId, boolean signOk, Outcome outcome,
                             String bodyDigest, String clientIp, long receivedAtMs) {

    /** 回调结论。库里存名字，不存序号（序号会随枚举重排静默改变含义）。 */
    public enum Outcome {
        /** 新落账。 */
        ACCEPTED,
        /** 已存在且内容一致：正常重复推送。 */
        DUPLICATE,
        /** 已存在但内容不同：篡改或渠道侧异常，必须告警。 */
        CONFLICT,
        /** 验签失败。 */
        BAD_SIGN,
        /** 金额与账本不一致。 */
        BAD_AMOUNT,
        /** 报文缺字段或格式错误。 */
        BAD_PAYLOAD,
        /** 时间戳超出重放窗口。 */
        STALE_TIMESTAMP,
        /** 渠道声明未支付（记录但不推进订单）。 */
        NOT_PAID,
        /** 其它明确拒绝。 */
        REJECTED
    }
}
