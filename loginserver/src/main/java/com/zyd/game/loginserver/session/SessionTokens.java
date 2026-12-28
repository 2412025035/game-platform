package com.zyd.game.loginserver.session;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;

/**
 * 会话凭证的生成：<b>不透明随机 token</b>（至少 128 位熵，CSPRNG）。
 *
 * <p><b>为什么不是「加密的用户信息」</b>（旧的 DES 方案）：可解密就等于可伪造出一个合法值、
 * 且 token 本身泄漏用户 id 与 IP。随机 token 的所有含义都在服务端存储里，
 * 于是能主动撤销、能轮换，泄露出去也只是一串无意义的字节（见 archive/plans/done/login-gateway-plan.md §5）。
 *
 * <p><b>为什么单独成类</b>：生成规则是「P0 冻结项」的一部分，测试要能断言
 * 「长度足够、字符集是 URL 安全、两次不同」，而不是去断一个随机数。
 */
public final class SessionTokens {

    /** 128 位熵 = 16 字节。 */
    private static final int TOKEN_BYTES = 16;

    /** URL 安全的 Base64，不带 padding：可以直接放进 JSON、查询串与日志以外的任何字段。 */
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();

    private final SecureRandom random;

    /** 生产构造：用 JDK 默认的安全随机源。 */
    public SessionTokens() {
        this(new SecureRandom());
    }

    /**
     * 测试构造：允许注入确定性的随机源。
     *
     * @param random 随机源；必须线程安全（{@link SecureRandom} 本身就是）
     */
    public SessionTokens(SecureRandom random) {
        this.random = Objects.requireNonNull(random, "random");
    }

    /**
     * 生成一个新 token。
     *
     * @return 22 个 URL 安全字符（16 字节的 Base64Url 无 padding）
     */
    public String newToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        return ENCODER.encodeToString(bytes);
    }

    /**
     * 常量时间比较两个 token。
     *
     * <p>任何路径上比较 token 都必须用它（不能用 {@link String#equals}）：
     * 普通比较会在第一个不同字符处提前返回，时间差可被用来逐位猜出 token。
     *
     * @return 两者都不为 null 且逐字节相同
     */
    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return java.security.MessageDigest.isEqual(
                a.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                b.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
