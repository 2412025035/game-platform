package com.zyd.game.paymentserver.channel;

/**
 * 渠道回调的验签与解析。
 *
 * <p><b>每个渠道一个实现</b>：签名算法、字段名、成功应答格式都不同（支付宝 RSA2、微信 MD5/HMAC、
 * 各类 SDK 各有约定）。用接口隔离，换渠道只加实现，不改回调控制器。
 *
 * <p><b>失败一律拒绝，且原因不区分</b>：对外只回 401 / 渠道约定的失败串，
 * 不在应答里透露「签名错」还是「订单不存在」—— 那等于给伪造者一个试探 Oracle。
 * 具体原因写 {@code pay_callback_log} 的 {@code Outcome}。
 */
public interface PayChannelVerifier {

    /** 渠道标识（与 URL 路径段、{@code pay.channels.<id>} 一致）。 */
    String channel();

    /**
     * 验签并解析。
     *
     * @param rawBody 原始请求字节（签名按原文计算，不能先反序列化再拼回去）
     * @param headers 只读的请求头（渠道常把签名放在头里）
     * @param nowMs   当前时刻（重放窗口判断）
     * @return 解析结果（成功或失败原因，永不抛网络/格式异常）
     */
    Parsed parse(byte[] rawBody, Headers headers, long nowMs);

    /** 请求头的只读视图（大小写不敏感）。 */
    interface Headers {
        /** @return 头值；不存在为 {@code null} */
        String get(String name);
    }

    /**
     * 解析结果：要么是可落账的通知，要么是确定的失败原因。
     *
     * @param outcome     {@code OK} / {@code BAD_SIGN} / {@code BAD_PAYLOAD} / {@code STALE_TIMESTAMP}
     * @param notification 成功时的通知内容；失败为 {@code null}
     */
    record Parsed(String outcome, CallbackNotification notification) {

        public static Parsed ok(CallbackNotification notification) {
            return new Parsed("OK", notification);
        }

        public static Parsed failed(String outcome) {
            return new Parsed(outcome, null);
        }

        public boolean isOk() {
            return notification != null;
        }
    }
}
