package com.zyd.game.risk;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * <b>按 (玩家, 指令) 的令牌桶限频</b>：进程内，无第三方依赖，由 {@link ThrottleService} 调用。
 *
 * <h2>为什么限频在本地做</h2>
 * 限频在指令入口的热路径上，必须快。异步去问风控服务会引入网络延迟，并且让风控服务
 * 成为游戏可用性的前置依赖（风控一挂全服卡）。这里只读本地内存里的桶，决策在别处算好。
 *
 * <h2>为什么键有容量上限</h2>
 * 键是「玩家 + 指令」，玩家数乘以指令种类可以很大；不设上限会被撑爆内存。
 * 超过上限按最久未使用淘汰（{@link LinkedHashMap} 访问顺序），被淘汰的键重新从满桶开始。
 *
 * <h2>规则是每次调用传入的</h2>
 * 桶只存令牌数与上次补充时间；容量/速率来自当前规则（随风险档位变化），
 * 所以同一个桶在风险升级后会自然变紧，不需要清空重建。
 *
 * <p><b>并发</b>：写路径用显式锁串行；临界区只有几次算术，指令处理本身是重的，这点锁开销可忽略。
 */
public final class CommandThrottle {

    private final int maxKeys;
    private final LongSupplier nowNanos;
    private final Map<String, Bucket> buckets;
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * @param maxKeys  跟踪的 (玩家, 指令) 键上限（必须为正）
     * @param nowNanos 纳秒时钟（生产用 {@code System::nanoTime}）
     */
    public CommandThrottle(int maxKeys, LongSupplier nowNanos) {
        if (maxKeys <= 0) {
            throw new IllegalArgumentException("maxKeys 必须为正：" + maxKeys);
        }
        this.maxKeys = maxKeys;
        this.nowNanos = nowNanos;
        this.buckets = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Bucket> eldest) {
                return size() > CommandThrottle.this.maxKeys;
            }
        };
    }

    /**
     * 尝试消耗一个令牌。
     *
     * @param userId    玩家 id
     * @param cmdKey    指令 key
     * @param rule      当前生效规则（已按风险档位衰减）
     * @return 取到为 {@code true}；超限为 {@code false}
     */
    public boolean tryAcquire(long userId, String cmdKey, ThrottleRule rule) {
        String key = userId + "|" + cmdKey;
        lock.lock();
        try {
            long now = nowNanos.getAsLong();
            Bucket bucket = buckets.get(key);
            if (bucket == null) {
                bucket = new Bucket(rule.capacity(), now);
                buckets.put(key, bucket);
            }
            return bucket.tryConsume(now, rule);
        } finally {
            lock.unlock();
        }
    }

    /** 当前跟踪的键数（用例断言淘汰语义）。 */
    int trackedKeys() {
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

        boolean tryConsume(long nowNanos, ThrottleRule rule) {
            double elapsedSeconds = Math.max(0L, nowNanos - lastNanos) / 1_000_000_000.0;
            // 容量取当前规则：风险升级后桶的上限随之下调，多余的令牌被截断。
            tokens = Math.min(rule.capacity(), tokens + elapsedSeconds * rule.refillPerSecond());
            lastNanos = nowNanos;
            if (tokens >= 1.0) {
                tokens -= 1.0;
                return true;
            }
            return false;
        }
    }
}
