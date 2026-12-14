package com.zyd.game.paymentserver.channel;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * HMAC-SHA256 验签的渠道实现（示例渠道 {@code hmac}）。
 *
 * <p><b>协议（部署契约）</b>：
 * <ul>
 *   <li>签名放在请求头 {@code X-Pay-Sign}，格式 {@code hex(hmacSha256(secret, rawBody))}；</li>
 *   <li>请求体是表单 {@code k=v&k=v}（URL 编码），必须含
 *       {@code orderId} / {@code thirdOrderId} / {@code amountCent} / {@code status}，
 *       可选 {@code paidTimeMs} / {@code timestamp}；</li>
 *   <li>{@code timestamp}（秒）超过重放窗口 → 拒绝。</li>
 * </ul>
 *
 * <p>真实渠道接入时另写实现（RSA2、证书链等），本类保留为联调与自测的参考实现。
 * 字段名与签名位置是<b>部署契约</b>：换渠道换实现，不改回调控制器。
 */
public final class HmacPayChannelVerifier implements PayChannelVerifier {

    /** 渠道标识。 */
    public static final String CHANNEL = "hmac";

    /** 签名头。 */
    public static final String SIGN_HEADER = "X-Pay-Sign";

    private final String secret;
    private final int replayWindowSeconds;

    /**
     * @param secret              签名密钥（空 = 该渠道未配置，一律拒绝）
     * @param replayWindowSeconds 重放窗口（秒）
     */
    public HmacPayChannelVerifier(String secret, int replayWindowSeconds) {
        this.secret = secret == null ? "" : secret;
        this.replayWindowSeconds = replayWindowSeconds <= 0 ? 300 : replayWindowSeconds;
    }

    @Override
    public String channel() {
        return CHANNEL;
    }

    @Override
    public Parsed parse(byte[] rawBody, Headers headers, long nowMs) {
        if (rawBody == null || rawBody.length == 0) {
            return Parsed.failed("BAD_PAYLOAD");
        }
        if (secret.isEmpty()) {
            // 未配置密钥时不能「跳过验签」：那正是参考实现被注释掉验签后的资损形态。
            return Parsed.failed("BAD_SIGN");
        }
        String provided = headers.get(SIGN_HEADER);
        String expected = sign(rawBody);
        if (!CallbackDigests.constantTimeEquals(expected, provided)) {
            return Parsed.failed("BAD_SIGN");
        }
        java.util.Map<String, String> form = parseForm(new String(rawBody, StandardCharsets.UTF_8));
        String orderId = form.get("orderId");
        String thirdOrderId = form.get("thirdOrderId");
        String amountText = form.get("amountCent");
        String status = form.get("status");
        if (isBlank(orderId) || isBlank(thirdOrderId) || isBlank(amountText) || isBlank(status)) {
            return Parsed.failed("BAD_PAYLOAD");
        }
        long amountCent;
        long paidTimeMs;
        try {
            amountCent = Long.parseLong(amountText.trim());
            paidTimeMs = form.containsKey("paidTimeMs") ? Long.parseLong(form.get("paidTimeMs").trim()) : 0L;
        } catch (NumberFormatException e) {
            return Parsed.failed("BAD_PAYLOAD");
        }
        if (amountCent <= 0) {
            return Parsed.failed("BAD_PAYLOAD");
        }
        String timestamp = form.get("timestamp");
        if (timestamp != null) {
            long seconds;
            try {
                seconds = Long.parseLong(timestamp.trim());
            } catch (NumberFormatException e) {
                return Parsed.failed("BAD_PAYLOAD");
            }
            if (Math.abs(nowMs / 1000 - seconds) > replayWindowSeconds) {
                return Parsed.failed("STALE_TIMESTAMP");
            }
        }
        boolean paid = "SUCCESS".equals(status.trim().toUpperCase(Locale.ROOT))
                || "PAID".equals(status.trim().toUpperCase(Locale.ROOT));
        return Parsed.ok(new CallbackNotification(orderId, thirdOrderId, amountCent, paidTimeMs, paid));
    }

    /** 计算签名（渠道侧同一算法；测试与联调用）。 */
    public String sign(byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return java.util.HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException("JDK 必须提供 HmacSHA256", e);
        }
    }

    private static java.util.Map<String, String> parseForm(String text) {
        java.util.Map<String, String> form = new java.util.LinkedHashMap<>();
        for (String pair : text.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            form.put(java.net.URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                    java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return form;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
