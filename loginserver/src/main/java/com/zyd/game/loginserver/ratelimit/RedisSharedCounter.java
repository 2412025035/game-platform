package com.zyd.game.loginserver.ratelimit;

import java.util.Objects;

import com.zyd.game.redis.RedisNode;

/**
 * 基于 Redis 的 {@link SharedCounter}：{@code INCR} + 首次自增时 {@code EXPIRE}。
 *
 * <p>固定窗口，不刷新 TTL：攻击者持续请求也不会把窗口越拖越长，窗口到期后计数归零，
 * 对共享出口（NAT）的误伤是有界的。
 *
 * <p><b>已知边界</b>：{@code INCR} 与 {@code EXPIRE} 不是一次原子操作。若进程恰好在两者之间崩溃，
 * 键会没有过期时间而永久保留。这是可接受的：键只在登录入口使用、数量有界，
 * 且 Redis 重启即清空；比每次请求都续 TTL 更不容易误伤。
 */
public final class RedisSharedCounter implements SharedCounter {

    /** 计数键前缀：与其他用途的键隔开。 */
    public static final String KEY_PREFIX = "rate:login:";

    private final RedisNode redis;

    public RedisSharedCounter(RedisNode redis) {
        this.redis = Objects.requireNonNull(redis, "redis");
    }

    @Override
    public long increment(String key, int windowSeconds) {
        if (windowSeconds <= 0) {
            throw new IllegalArgumentException("窗口必须为正（秒）：" + windowSeconds);
        }
        Long count = redis.incr(KEY_PREFIX + key);
        if (count == null) {
            // RedisNode 的契约是返回自增后的值；null 说明实现违约，按失败处理而不是当成 0。
            throw new IllegalStateException("Redis INCR 返回 null：" + key);
        }
        if (count == 1L) {
            redis.expire(KEY_PREFIX + key, windowSeconds);
        }
        return count;
    }
}
