package com.zyd.game.loginserver.ratelimit;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>按维度（设备 / 账号）的令牌桶限流</b>：与按地址的 {@link TokenBucketRateLimiter} 并列，不是替代。
 *
 * <h2>为什么地址之外还要设备维度</h2>
 * 地址会被 NAT 与代理共享（网吧、公司、运营商），单看地址既容易误伤、又挡不住「换 IP 的脚本」。
 * 设备指纹（{@code facilityId}）在换 IP 后仍然稳定，是刷号成本更高的维度。
 * <b>但设备指纹也可以被伪造</b>，所以它是叠加的一层，不是唯一判据。
 *
 * <h2>为什么键带维度前缀</h2>
 * 同一个字符串既可能是设备也可能是账号；用 {@code d:}/{@code a:} 前缀把两类键分开，
 * 避免「某个账号 id 恰好等于某个设备串」时互相吃到对方的令牌。
 *
 * <h2>为什么有容量上限</h2>
 * 键来自请求（可伪造）。不设上限时，随机设备串就能把本类变成内存放大器；
 * 超过上限按最久未使用淘汰，被淘汰的键重新从满桶开始。
 *
 * <h2>fail-open 的边界</h2>
 * 空 / 空白键<b>不参与限流</b>（不是「当成同一个空键」）：拿不到设备时不能把所有玩家塞进一个桶，
 * 那等于把全服限成一个人。拿不到就不判，交给地址维度兜底。
 *
 * <p><b>并发</b>：显式 {@link ReentrantLock}；临界区只有几次算术。
 */
public final class DimensionRateLimiter {

    /** 维度前缀：设备。 */
    public static final String DEVICE = "d:";

    /** 维度前缀：账号。 */
    public static final String ACCOUNT = "a:";

    private final double permitsPerSecond;
    private final int maxKeys;
    private final java.util.function.LongSupplier nowNanos;

    private final Map<String, Bucket> buckets;

    private final ReentrantLock lock = new ReentrantLock();

    /**
     * @param permitsPerSecond 每秒补充的令牌数（桶容量同为该值）
     * @param maxKeys          跟踪的键上限（必须为正）
     * @param nowNanos         纳秒时钟（用例注入固定时钟）
     */
    public DimensionRateLimiter(double permitsPerSecond, int maxKeys,
                                java.util.function.LongSupplier nowNanos) {
        if (permitsPerSecond <= 0) {
            throw new IllegalArgumentException("permitsPerSecond 必须为正：" + permitsPerSecond);
        }
        if (maxKeys <= 0) {
            throw new IllegalArgumentException("maxKeys 必须为正：" + maxKeys);
        }
        this.permitsPerSecond = permitsPerSecond;
        this.maxKeys = maxKeys;
        this.nowNanos = Objects.requireNonNull(nowNanos, "nowNanos");
        this.buckets = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Bucket> eldest) {
                return size() > DimensionRateLimiter.this.maxKeys;
            }
        };
    }

    /**
     * 尝试取一个令牌。
     *
     * @param dimensionKey 已带维度前缀的键（见 {@link #key(String, String)}）
     * @return 取到为 {@code true}；键为空时<b>恒为 {@code true}</b>（不判）；超限为 {@code false}
     */
    public boolean tryAcquire(String dimensionKey) {
        if (dimensionKey == null || dimensionKey.isBlank()) {
            return true;
        }
        String key = dimensionKey.trim();
        lock.lock();
        try {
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

    /**
     * 拼一个维度键。
     *
     * @param prefix 维度前缀（{@link #DEVICE} / {@link #ACCOUNT}）
     * @param value  取值；空值返回 {@code null}（调用方据此跳过限流）
     */
    public static String key(String prefix, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return Objects.requireNonNull(prefix, "prefix") + value.trim();
    }

    /** 当前跟踪的键数（用例断言淘汰语义）。 */
    public int trackedKeys() {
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
