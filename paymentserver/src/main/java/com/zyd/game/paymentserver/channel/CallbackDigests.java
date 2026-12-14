package com.zyd.game.paymentserver.channel;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 回调处理的公共工具：报文摘要与常量时间比较。
 *
 * <p><b>为什么记摘要而不是原文</b>：审计只需要「同一份报文是否重复出现」，摘要足够；
 * 原文含签名与渠道凭据片段，落库/日志都会扩散敏感数据。
 */
public final class CallbackDigests {

    private CallbackDigests() {
    }

    /** 原始报文的 sha256 hex（不保留原文）。 */
    public static String sha256Hex(byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(body == null ? new byte[0] : body));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 必须提供 SHA-256", e);
        }
    }

    /** 规范化载荷的 sha256 hex（下单与回调必须用同一份规范化写法，否则摘要不可比）。 */
    public static String sha256Hex(String text) {
        return sha256Hex(text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 常量时间比较：签名校验不能用 {@code String.equals}（会按首个不同字节提前返回）。
     *
     * @return 长度与内容都相同才为 {@code true}
     */
    public static boolean constantTimeEquals(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}
