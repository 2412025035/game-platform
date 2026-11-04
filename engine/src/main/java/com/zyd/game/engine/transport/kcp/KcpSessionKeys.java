package com.zyd.game.engine.transport.kcp;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * <b>每会话密钥</b>的派生：由“端点 PSK + 登录凭证”推出这条 KCP 会话专用的 AES-256 密钥。
 *
 * <h2>为什么是“派生”而不是“下发”</h2>
 * 登录凭证（16 字节一次性 token）本来就要经<b>可靠通道</b>（TCP/WS）放进登录响应 ——
 * 它已经是“服务端发给这个客户端、别人猜不到”的一次性材料。把它当 HKDF 的 IKM，
 * 两端各自算出同一把会话密钥：
 * <ul>
 *   <li><b>不改协议</b>：{@code completeLogin} 仍然只返回 16 字节凭证，认领帧仍是 22 字节；</li>
 *   <li><b>不需要新字段</b>：登录响应里不用再塞 32 字节密钥；</li>
 *   <li><b>每会话唯一</b>：不同凭证派生出不同密钥（GCM 的 nonce/key 复用面被压到单条会话）。</li>
 * </ul>
 * <b>前提</b>：客户端与引擎持有同一个 PSK（配置项 {@code kcp.aead.key}）。所以它是
 * “PSK 的加固版”，不是“完全不用 PSK”。可靠通道若是明文 TCP，凭证可能被旁观 ——
 * 但拿到凭证的人<b>还要有 PSK</b> 才能派生；要让凭证本身也不可窥探，可靠通道必须用 TLS。
 *
 * <h2>算法（两端必须逐字节一致，改这里等于改协议）</h2>
 * <pre>
 * PRK  = HMAC-SHA256(PSK, ticket)                 // HKDF-Extract
 * OKM  = HMAC-SHA256(PRK, "kcp-aead-v1" || 0x01)  // HKDF-Expand，32 字节 = 一个块
 * keyId = 前 4 字节(HMAC-SHA256(PRK, "keyid:" + n)) &amp; 0x7FFFFFFF
 *         取第一个非 0 且不等于 PSK keyId 的值（n 从 0 递增；碰撞概率极低）
 * </pre>
 * <b>不要</b>把 {@code keyId} 改成“随机数”：两端必须算出同一个值，否则服务端按 keyId 找不到钥匙。
 *
 * <h2>并发约定</h2>
 * 纯函数；每次调用新建 {@link Mac}（派生只在登录/建连时发生，不在热路径上）。
 */
public final class KcpSessionKeys {

    /** HKDF 的 info 前缀（协议契约：改它会让新旧客户端互相解不开）。 */
    public static final String INFO = "kcp-aead-v1";

    /** 登录凭证的字节数（与 {@code UdpClaimRegistry.TOKEN_BYTES} 一致）。 */
    public static final int TICKET_BYTES = 16;

    private static final byte[] EXPAND_INFO =
            (INFO + "\u0001").getBytes(StandardCharsets.UTF_8);

    private KcpSessionKeys() {
    }

    /**
     * 由 PSK 与登录凭证派生这条会话的密钥。
     *
     * @param psk    端点 PSK（{@code kcp.aead.key}）
     * @param ticket 登录凭证（16 字节；{@code completeLogin} 的返回值）
     * @return 会话密钥（keyId 由派生得到，不等于 PSK 的 keyId）
     * @throws IllegalArgumentException 凭证长度不对（编程错误，不是外部输入）
     */
    public static KcpAead derive(KcpAead psk, byte[] ticket) {
        if (psk == null) {
            throw new IllegalArgumentException("KcpSessionKeys.derive 需要 PSK（kcp.aead.key）");
        }
        if (ticket == null || ticket.length != TICKET_BYTES) {
            throw new IllegalArgumentException("登录凭证必须是 " + TICKET_BYTES + " 字节，实际="
                    + (ticket == null ? "null" : ticket.length + " 字节"));
        }
        byte[] prk = hmac(psk.pskBytes(), ticket);
        byte[] okm = hmac(prk, EXPAND_INFO);
        return KcpAead.fromKey(okm, deriveKeyId(psk, prk), "derived");
    }

    private static int deriveKeyId(KcpAead psk, byte[] prk) {
        for (int counter = 0; counter < 100; counter++) {
            byte[] info = ("keyid:" + counter).getBytes(StandardCharsets.UTF_8);
            int keyId = readInt(hmac(prk, info), 0) & 0x7FFFFFFF;
            if (keyId != 0 && keyId != psk.keyId()) {
                return keyId;
            }
        }
        // 概率上不可能（每次 31 位随机）。真到了说明 SHA-256/HMAC 被换掉了，必须响亮失败。
        throw new IllegalStateException("无法为登录凭证派生非零 keyId（100 次都撞上 0 或 PSK keyId）");
    }

    private static byte[] hmac(byte[] key, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("当前 JDK 不支持 HmacSHA256", e);
        }
    }

    private static int readInt(byte[] source, int offset) {
        return ((source[offset] & 0xFF) << 24) | ((source[offset + 1] & 0xFF) << 16)
                | ((source[offset + 2] & 0xFF) << 8) | (source[offset + 3] & 0xFF);
    }
}
