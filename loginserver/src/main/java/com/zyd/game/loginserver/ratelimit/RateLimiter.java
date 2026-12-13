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

    /**
     * @param properties 限流配置；关闭时为 {@code null} 实现
     * @param nowNanos   纳秒时钟（生产用 {@code System::nanoTime}）
     */
    public RateLimiter(LoginProperties.RateLimit properties, java.util.function.LongSupplier nowNanos) {
        this.limiter = properties != null && properties.enabled()
                ? new TokenBucketRateLimiter(properties.permitsPerSecond(), properties.maxClients(), nowNanos)
                : null;
    }

    /** 是否启用（用例断言「关闭时不做任何事」）。 */
    public boolean enabled() {
        return limiter != null;
    }

    /**
     * 检查并消耗一个令牌。
     *
     * @param client 客户端地址
     * @throws ResponseStatusException 429（超限）
     */
    public void check(String client) {
        if (limiter != null && !limiter.tryAcquire(client)) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "请求过于频繁，请稍后再试");
        }
    }

    /** 受保护的路径（用于部署文档与用例对齐）。 */
    public static List<String> protectedPaths() {
        return List.of("/login/auth", "/login/zones", "/login/choose", "/login/authIdCard");
    }
}
