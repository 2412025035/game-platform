package com.zyd.game.loginserver.ratelimit;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 按客户端地址的<b>令牌桶限流</b>（进程内，无第三方依赖）。
 *
 * <p><b>为什么需要它</b>：登录与实名是公网入口，未限流时一个脚本就能把渠道鉴权与
 * 互调打满（见 archive/plans/done/login-gateway-plan.md §7 P5）。
 *
 * <p><b>为什么是令牌桶而不是固定窗口</b>：固定窗口在边界上允许两倍突发
 * （第 1 秒末尾 N 次 + 第 2 秒开头 N 次）；令牌桶按时间平滑补充，突发上限就是桶容量。
 *
 * <p><b>为什么有容量上限</b>：键是客户端地址，而地址可以是伪造的（{@code X-Forwarded-For}）。
 * 不设上限时，攻击者用随机地址就能让本类变成内存放大器。超过上限后按
 * 「最久未使用」淘汰（{@link LinkedHashMap} 的访问顺序），被淘汰的地址重新从满桶开始。
 *
 * <p><b>并发</b>：写路径用显式锁串行；临界区只有几次算术，登录是低频动作，不值得更复杂的结构。
 */
public final class TokenBucketRateLimiter {

    private final double permitsPerSecond;
    private final int maxClients;
    private final java.util.function.LongSupplier nowNanos;

    private final Map<String, Bucket> buckets;

    /** 桶表互斥：临界区只有几次算术，登录是低频动作，不值得更复杂的结构。 */
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * @param permitsPerSecond 每秒补充的令牌数（桶容量同为该值）
     * @param maxClients       跟踪的地址上限（必须为正）
     * @param nowNanos         纳秒时钟（用例注入固定时钟）
     */
    public TokenBucketRateLimiter(double permitsPerSecond, int maxClients, java.util.function.LongSupplier nowNanos) {
        if (permitsPerSecond <= 0) {
            throw new IllegalArgumentException("permitsPerSecond 必须为正：" + permitsPerSecond);
        }
        if (maxClients <= 0) {
            throw new IllegalArgumentException("maxClients 必须为正：" + maxClients);
        }
        this.permitsPerSecond = permitsPerSecond;
        this.maxClients = maxClients;
        this.nowNanos = Objects.requireNonNull(nowNanos, "nowNanos");
        this.buckets = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Bucket> eldest) {
                return size() > TokenBucketRateLimiter.this.maxClients;
            }
        };
    }

    /**
     * 尝试取一个令牌。
     *
     * @param client 客户端地址（{@code null} / 空白按 {@code unknown} 计）
     * @return 取到为 {@code true}；超限为 {@code false}（调用方回 429）
     */
    public boolean tryAcquire(String client) {
        lock.lock();
        try {
            String key = client == null || client.isBlank() ? "unknown" : client;
            long now = nowNanos.getAsLong();
            Bucket bucket = buckets.get(key);
            if (bucket == null) {
                bucket = new Bucket(permitsPerSecond, now);
                buckets.put(key, bucket);
            }
            return bucket.tryConsume(now, permitsPerSecond);
        } finally {
            lock.unlock();
        }
    }

    /** 当前跟踪的地址数（用例断言淘汰语义）。 */
    public int trackedClients() {
        lock.lock();
        try {
            return buckets.size();
        } finally {
            lock.unlock();
        }
    }

    /** 单个令牌桶：{@code tokens} 是当前令牌数，{@code lastNanos} 是上次补充时间。 */
    private static final class Bucket {

        private double tokens;

        private long lastNanos;

        Bucket(double capacity, long nowNanos) {
            this.tokens = capacity;
            this.lastNanos = nowNanos;
        }

        boolean tryConsume(long nowNanos, double permitsPerSecond) {
            double elapsedSeconds = Math.max(0L, nowNanos - lastNanos) / 1_000_000_000.0;
            tokens = Math.min(permitsPerSecond, tokens + elapsedSeconds * permitsPerSecond);
            lastNanos = nowNanos;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
