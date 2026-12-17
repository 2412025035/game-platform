package com.zyd.game.loginserver.device;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * <b>设备指纹</b>：把客户端上报的原始特征规范化并哈希成稳定 {@code DeviceId}。
 *
 * <h2>为什么哈希而不是直接用 facilityId</h2>
 * {@code facilityId} 是客户端自己生成的字符串：可随意伪造、可带空白、长度可达 512 字节。
 * 用哈希后的定长 id 作档案键，既统一了键长度，也避免把客户端原始内容直接当键写进存储
 * （其中的分隔符会破坏键结构）。{@code facilityId} 仍然参与哈希，所以换设备 id 就是换指纹。
 *
 * <h2>规范化规则</h2>
 * 每个字段 {@code trim} 后转小写；{@code null} 与空串都视为「没有该字段」，<b>不参与哈希</b>。
 * 这保证「{@code Windows} / {@code windows }」是同一台设备，而「没报 UA」不会与
 * 「报了某个空 UA」混为一谈。
 *
 * <h2>已知边界</h2>
 * 指纹只能提高刷号成本，不能证明身份：客户端可以每次伪造不同的 facilityId。
 * 因此它只作为档案与旁证维度，处置仍靠多层证据叠加（见联盟关联分析）。
 *
 * <p><b>并发</b>：无状态，纯函数。
 */
public final class DeviceFingerprintService {

    /** 字段分隔符：不可能出现在规范化后的字段里（字段都 trim 过）。 */
    private static final char SEPARATOR = '\u001f';

    /** 没有任何字段时返回 {@code null}：不能把「什么都没报」的客户端都算成同一台设备。 */
    public String deviceIdOf(DeviceFingerprint fingerprint) {
        Objects.requireNonNull(fingerprint, "fingerprint");
        StringBuilder canonical = new StringBuilder();
        append(canonical, fingerprint.facilityId());
        append(canonical, fingerprint.os());
        append(canonical, fingerprint.clientVersion());
        append(canonical, fingerprint.userAgent());
        append(canonical, fingerprint.screen());
        append(canonical, fingerprint.timezone());
        append(canonical, fingerprint.language());
        append(canonical, fingerprint.canvasHash());
        if (canonical.length() == 0) {
            return null;
        }
        return sha256Hex(canonical.toString());
    }

    private static void append(StringBuilder target, String value) {
        if (value == null) {
            return;
        }
        String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
        if (normalized.isEmpty()) {
            return;
        }
        if (target.length() > 0) {
            target.append(SEPARATOR);
        }
        target.append(normalized);
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // 标准 JDK 必有 SHA-256；没有说明运行环境被破坏。
            throw new IllegalStateException("运行环境缺少 SHA-256", e);
        }
    }
}
