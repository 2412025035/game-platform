package com.zyd.game.risk;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;

/**
 * <b>客户端上报的校验（纯计算）</b>：时间戳可信度与载荷指纹。
 *
 * <h2>为什么服务端永远不「相信」客户端</h2>
 * 上报的 {@code clientTs} 只用来判断「这条埋点是否值得分析」，绝不用于限频、判定间隔等
 * 安全决策（那些一律用服务端时钟）。偏差过大说明客户端时钟错、或被改了时间戳，
 * 两者都让这条数据没有意义。
 *
 * <h2>payloadHash 能证明什么、不能证明什么</h2>
 * 它只证明「客户端发来的载荷与它声称的内容一致」（防传输/拼接错误、便于两侧对账），
 * <b>不能</b>证明客户端是诚实的：脚本可以自己算这个 hash。真正的约束在服务端：
 * 限频、序列特征、门禁拒绝数，以及 {@link ProofOfWork}（要花算力的那一侧）。
 *
 * <h2>为什么在这里</h2>
 * 校验口径只有一份，登录服与游戏服都依赖 {@code risk}，不能各写一套「偏差多少算过期」。
 */
public final class ClientReportValidator {

    /** 默认允许的最大时间偏差：5 分钟（足够覆盖时钟漂移，又短到能挡伪造成旧数据）。 */
    public static final long DEFAULT_MAX_SKEW_MS = 5 * 60_000L;

    private final long maxSkewMs;

    public ClientReportValidator(long maxSkewMs) {
        if (maxSkewMs <= 0) {
            throw new IllegalArgumentException("maxSkewMs 必须为正：" + maxSkewMs);
        }
        this.maxSkewMs = maxSkewMs;
    }

    public static ClientReportValidator defaults() {
        return new ClientReportValidator(DEFAULT_MAX_SKEW_MS);
    }

    /**
     * 时间戳是否在可接受范围内（双向：太旧与来自未来都拒绝）。
     *
     * @param clientTsMs 客户端时间戳
     * @param serverTsMs 服务端当前时间
     */
    public boolean timestampAcceptable(long clientTsMs, long serverTsMs) {
        if (clientTsMs <= 0) {
            return false;
        }
        return Math.abs(serverTsMs - clientTsMs) <= maxSkewMs;
    }

    /**
     * 校验载荷指纹。
     *
     * @param payload  客户端上报的载荷（原样字节）
     * @param claimed  客户端声称的 hex 指纹（大小写不敏感）
     * @return 一致时返回规范化后的载荷，否则空（调用方据此丢弃并计数）
     */
    public Optional<String> verifyPayload(byte[] payload, String claimed) {
        if (payload == null || claimed == null || claimed.isBlank()) {
            return Optional.empty();
        }
        String actual = payloadHash(payload);
        return actual.equalsIgnoreCase(claimed.trim())
                ? Optional.of(new String(payload, StandardCharsets.UTF_8))
                : Optional.empty();
    }

    /** 载荷的 SHA-256 小写 hex（服务端也可以用它生成对账值）。 */
    public static String payloadHash(byte[] payload) {
        if (payload == null) {
            throw new IllegalArgumentException("payload 不能为空");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(payload));
        } catch (NoSuchAlgorithmException e) {
            // JDK 必须带 SHA-256；缺失是运行环境损坏，不是可恢复的错误。
            throw new IllegalStateException("当前 JDK 不支持 SHA-256", e);
        }
    }
}
