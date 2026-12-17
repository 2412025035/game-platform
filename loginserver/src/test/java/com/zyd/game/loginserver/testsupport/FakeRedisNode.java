package com.zyd.game.loginserver.testsupport;

import java.util.HashMap;
import java.util.Map;

import com.zyd.game.redis.RedisNode;

/**
 * 内存版 {@link RedisNode}：用例不必起 Redis。
 *
 * <p>只实现语义相关的部分：键值、过期（按秒记录，`get` 时检查）、mset 的原子性。
 * 时间由用例控制（{@link #advanceSeconds}），不读墙上时钟。
 */
public class FakeRedisNode implements RedisNode {

    private final Map<String, String> values = new HashMap<>();
    private final Map<String, Long> expireAt = new HashMap<>();
    private long nowSeconds;

    @Override
    public String get(String key) {
        if (isExpired(key)) {
            return null;
        }
        return values.get(key);
    }

    @Override
    public String set(String key, String value) {
        values.put(key, value);
        expireAt.remove(key);
        return "OK";
    }

    @Override
    public synchronized String setex(String key, String value, int seconds) {
        set(key, value);
        expire(key, seconds);
        return "OK";
    }

    @Override
    public synchronized String getDel(String key) {
        String value = get(key);
        if (value != null) {
            del(key);
        }
        return value;
    }

    @Override
    public synchronized boolean compareAndSet(String key, String expected, String newValue, int ttlSeconds) {
        String current = get(key);
        boolean matches = expected == null ? current == null : expected.equals(current);
        if (!matches) {
            return false;
        }
        setex(key, newValue, ttlSeconds);
        return true;
    }

    @Override
    public synchronized boolean compareAndDeleteBoth(String primaryKey, String secondaryKey, String expected) {
        String current = get(primaryKey);
        if (current == null || !current.equals(expected)) {
            return false;
        }
        del(primaryKey);
        del(secondaryKey);
        return true;
    }

    @Override
    public Long del(String key) {
        boolean present = get(key) != null;
        values.remove(key);
        expireAt.remove(key);
        return present ? 1L : 0L;
    }

    @Override
    public Long incr(String key) {
        // 与真实 Redis 一致：已过期的键视为不存在，从 0 重新开始；自增不清除已有的 TTL。
        String current = get(key);
        long next = Long.parseLong(current == null ? "0" : current) + 1;
        values.put(key, Long.toString(next));
        return next;
    }

    @Override
    public Long expire(String key, int seconds) {
        if (!values.containsKey(key)) {
            return 0L;
        }
        expireAt.put(key, nowSeconds + seconds);
        return 1L;
    }

    @Override
    public String mset(Map<String, String> keyValues) {
        keyValues.forEach(this::set);
        return "OK";
    }

    @Override
    public void close() {
        values.clear();
        expireAt.clear();
    }

    /** 推进时间（秒），用于断言过期。 */
    public void advanceSeconds(long seconds) {
        nowSeconds += seconds;
    }

    /** 某个键当前是否还在（未过期）。 */
    public boolean has(String key) {
        return get(key) != null;
    }

    /** 剩余过期时间（秒）；没有设置过期返回 -1。 */
    public long ttl(String key) {
        Long at = expireAt.get(key);
        return at == null ? -1 : at - nowSeconds;
    }

    private boolean isExpired(String key) {
        Long at = expireAt.get(key);
        if (at != null && nowSeconds >= at) {
            values.remove(key);
            expireAt.remove(key);
            return true;
        }
        return false;
    }
}
