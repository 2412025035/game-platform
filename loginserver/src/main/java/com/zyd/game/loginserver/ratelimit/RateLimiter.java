package com.zyd.game.loginserver.ratelimit;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import com.zyd.game.loginserver.LoginProperties;

/**
 * 限流的装配与入口检查。
 *
 * <p><b>关闭时零开销</b>：{@link LoginProperties.RateLimit#enabled()} 为 {@code false} 时
 * {@link #check(String)} 直接返回，不建桶、不计数。
 *
 * <p><b>为什么按地址而不是按账号</b>：登录时还没有账号（渠道鉴权之前），
 * 实名时虽有一次性 idCardTicket，但攻击者可以不断换凭证；地址是此时唯一可用的维度。
 */
public final class RateLimiter {

    private final TokenBucketRateLimiter limiter;

    /** 按设备/账号的第二层；{@code null} = 未启用（与地址层共用同一个开关）。 */
    private final DimensionRateLimiter dimensions;

    /** 跨实例的共享计数层；{@code null} = 未配置（退化为纯进程内限流）。 */
    private final RateLimitService shared;

    /**
     * 不接共享计数：只做进程内限流。
     *
     * @param properties 限流配置；关闭时为 {@code null} 实现
     * @param nowNanos   纳秒时钟（生产用 {@code System::nanoTime}）
     */
    public RateLimiter(LoginProperties.RateLimit properties, java.util.function.LongSupplier nowNanos) {
        this(properties, nowNanos, null);
    }

    /**
     * @param properties 限流配置；关闭时为 {@code null} 实现
     * @param nowNanos   纳秒时钟（生产用 {@code System::nanoTime}）
     * @param shared     跨实例共享计数层；{@code null} = 不启用
     */
    public RateLimiter(LoginProperties.RateLimit properties, java.util.function.LongSupplier nowNanos,
                       RateLimitService shared) {
        boolean enabled = properties != null && properties.enabled();
        this.limiter = enabled
                ? new TokenBucketRateLimiter(properties.permitsPerSecond(), properties.maxClients(), nowNanos)
                : null;
        // 设备/账号维度的额度更紧：同一设备每秒允许的次数应低于同一地址，
        // 因为一台机器开一堆号正是要挡的行为。按地址额度的四分之一、至少每秒 1 次。
        this.dimensions = enabled
                ? new DimensionRateLimiter(Math.max(1.0, properties.permitsPerSecond() / 4.0),
                        properties.maxClients(), nowNanos)
                : null;
        this.shared = enabled ? shared : null;
    }

    /** 是否启用（用例断言「关闭时不做任何事」）。 */
    public boolean enabled() {
        return limiter != null;
    }

    /**
     * 检查并消耗一个令牌（只按地址）。
     *
     * @param client 客户端地址
     * @throws ResponseStatusException 429（超限）
     */
    public void check(String client) {
        if (limiter != null && !limiter.tryAcquire(client)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "请求过于频繁，请稍后再试");
        }
    }

    /**
     * 检查并消耗地址 + 维度令牌。
     *
     * <p>地址超限先拒（最廉价的维度）；再看设备/账号。空维度不判（见 {@link DimensionRateLimiter}）。
     *
     * @param client    客户端地址
     * @param dimension 已带前缀的维度键（可空）；见 {@link DimensionRateLimiter#key}
     * @throws ResponseStatusException 429（任一维度超限）
     */
    public void check(String client, String dimension) {
        check(client);
        if (dimensions != null && dimension != null && !dimensions.tryAcquire(dimension)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "该设备操作过于频繁，请稍后再试");
        }
    }

    /**
     * 跨实例的共享计数检查（软/硬两档）。
     *
     * <p>没配共享计数、或限流关闭时恒为 {@link RateLimitDecision#ALLOW}。
     * 计数器不可用时也放行（fail-open），见 {@link RateLimitService}。
     *
     * @param dimension 已带前缀的维度键（可空）
     */
    public RateLimitDecision checkShared(String dimension) {
        if (shared == null || dimension == null || dimension.isBlank()) {
            return RateLimitDecision.ALLOW;
        }
        return shared.check(dimension);
    }

    /** 受保护的路径（用于部署文档与用例对齐）。 */
    public static List<String> protectedPaths() {
        return List.of("/login/auth", "/login/zones", "/login/choose", "/login/authIdCard");
    }
}
