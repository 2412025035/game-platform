package com.zyd.game.paymentserver;

import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 支付入口配置（{@code pay.*}）。
 *
 * <p><b>缺配置的表现必须是启动失败并指名是哪一项</b>，而不是静默降级：
 * 没有数据库就落不了账，没有渠道密钥就验不了签（而验不了签时「放行」等于任何人都能伪造回调）。
 *
 * @param db        订单账本（{@code platform_pay}）
 * @param channels  渠道标识 → 验签配置；未列出的渠道一律拒绝（fail-closed）
 * @param deliver   发货对端（游戏服）
 * @param reconcile 对账任务
 * @param rateLimit 回调限流
 */
@ConfigurationProperties(prefix = "pay")
public record PayProperties(Db db, Map<String, Channel> channels, Deliver deliver, Reconcile reconcile,
                            RateLimit rateLimit) {

    public PayProperties {
        channels = channels == null ? Map.of() : Map.copyOf(channels);
        reconcile = reconcile == null ? Reconcile.defaults() : reconcile;
        rateLimit = rateLimit == null ? RateLimit.disabled() : rateLimit;
    }

    /**
     * 订单账本连接。
     *
     * @param url      JDBC URL（MySQL 需带 {@code permitMysqlScheme=true}）
     * @param user     数据库账号
     * @param password 数据库口令（不进日志）
     * @param driver   JDBC 驱动类名
     */
    public record Db(String url, String user, String password, String driver) {
    }

    /**
     * 一个渠道的验签配置。
     *
     * <p>密钥只从环境变量或资源库注入，不落仓库。
     *
     * @param verifier       验签实现类型名（可扩展；内置见 {@code channel} 包）
     * @param secret         签名密钥（HMAC 类渠道）
     * @param publicKey      公钥（RSA 类渠道）
     * @param allowedIpCidr  来源地址白名单（逗号分隔 CIDR）；空 = 不限制
     * @param replayWindowSeconds 时间戳重放窗口（秒）
     */
    public record Channel(String verifier, String secret, String publicKey, String allowedIpCidr,
                          int replayWindowSeconds) {

        public Channel {
            replayWindowSeconds = replayWindowSeconds <= 0 ? 300 : replayWindowSeconds;
        }
    }

    /**
     * 发货对端。
     *
     * @param peer       游戏服互调地址 {@code host:port}
     * @param token      互调口令（对端配了 userCall.token 时必须一致）
     * @param deadlineMs 单次调用超时；超时记为 {@code UNKNOWN}，不换 id 重发
     */
    public record Deliver(String peer, String token, long deadlineMs) {

        public Deliver {
            deadlineMs = deadlineMs <= 0 ? 2_000 : deadlineMs;
        }
    }

    /**
     * 对账任务。
     *
     * @param enabled       是否启用
     * @param intervalMs    扫描间隔
     * @param backoffBaseMs 退避基数（按 RetryCount 指数增长）
     * @param maxAttempts   自动重试上限；超过后转人工（状态不变，只堆 RetryCount）
     */
    public record Reconcile(boolean enabled, long intervalMs, long backoffBaseMs, int maxAttempts) {

        public Reconcile {
            intervalMs = intervalMs <= 0 ? 60_000 : intervalMs;
            backoffBaseMs = backoffBaseMs <= 0 ? 30_000 : backoffBaseMs;
            maxAttempts = maxAttempts <= 0 ? 20 : maxAttempts;
        }

        public static Reconcile defaults() {
            return new Reconcile(true, 60_000, 30_000, 20);
        }
    }

    /**
     * 回调限流（按客户端地址的令牌桶）。
     *
     * @param enabled          是否启用
     * @param permitsPerSecond 每秒补充的令牌数（桶容量同为该值）
     * @param maxClients       跟踪的地址上限
     * @param trustForwardedFor 是否信任 {@code X-Forwarded-For}（只在受信反向代理之后才可打开）
     */
    public record RateLimit(boolean enabled, double permitsPerSecond, int maxClients, boolean trustForwardedFor) {

        public RateLimit {
            if (enabled && permitsPerSecond <= 0) {
                throw new IllegalArgumentException("pay.rateLimit.permitsPerSecond 必须为正：" + permitsPerSecond);
            }
            if (maxClients <= 0) {
                maxClients = 10_000;
            }
        }

        public static RateLimit disabled() {
            return new RateLimit(false, 0, 10_000, false);
        }
    }
}
