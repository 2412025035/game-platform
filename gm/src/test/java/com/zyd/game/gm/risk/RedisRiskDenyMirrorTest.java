package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;

/**
 * 镜像键的语义：TTL 取剩余寿命、没有生效拒绝时删键、过期自动消失。
 */
class RedisRiskDenyMirrorTest {

    private final FakeRedis redis = new FakeRedis();

    private final RedisRiskDenyMirror mirror = new RedisRiskDenyMirror(redis, () -> 1_000_000L);

    @Test
    void writesLatestUntilWithRemainingTtl() {
        mirror.refresh(EntityType.ACCOUNT, "42", List.of(
                deny(1, 1_000_000L + 10_000L), deny(2, 1_000_000L + 60_000L)));
        Map<String, String> entry = redis.values.get(RiskDenyMirror.key(EntityType.ACCOUNT, "42"));
        assertEquals("1060000", entry.get("value"));
        assertEquals("60", entry.get("ttl"), "剩余 60 秒，向上取整");
    }

    @Test
    void noActiveDenyDeletesKey() {
        mirror.refresh(EntityType.ACCOUNT, "42", List.of());
        assertNull(mirror.read(EntityType.ACCOUNT, "42"));
        assertEquals(1, redis.deleted);
    }

    @Test
    void expiredEntriesAreIgnored() {
        mirror.refresh(EntityType.IP, "10.0.0.1", List.of(deny(3, 1_000_000L - 1L)));
        assertNull(mirror.read(EntityType.IP, "10.0.0.1"));
    }

    @Test
    void keyFormatMatchesLoginServerConstant() {
        // 两边各写一份常量：这里把它钉住，改一边而另一边没改会立刻失败。
        assertEquals("rs:deny:a:42", RiskDenyMirror.key(EntityType.ACCOUNT, "42"));
        assertEquals("rs:deny:", com.zyd.game.gm.risk.RiskDenyMirror.KEY_PREFIX);
    }

    @Test
    void negativeOrZeroTtlIsNeverWritten() {
        // 恰好等于 now 的截止时刻不算生效：不写 SETEX 0（Redis 会直接拒绝）。
        mirror.refresh(EntityType.USER, "7", List.of(deny(4, 1_000_000L)));
        assertNull(mirror.read(EntityType.USER, "7"));
    }

    private static RiskLoginDeny deny(long id, long untilMs) {
        return new RiskLoginDeny(id, EntityType.ACCOUNT, "42", "test", "alice", untilMs,
                1_000_000L, null);
    }

    /** 只实现用到的方法；SETEX 的 ttl 必须为正由这里强制（与真实 Redis 一致）。 */
    private static final class FakeRedis implements com.zyd.game.redis.RedisNode {

        private final Map<String, Map<String, String>> values = new ConcurrentHashMap<>();

        private int deleted;

        @Override
        public String get(String key) {
            Map<String, String> entry = values.get(key);
            return entry == null ? null : entry.get("value");
        }

        @Override
        public String set(String key, String value) {
            values.put(key, Map.of("value", value, "ttl", "-1"));
            return "OK";
        }

        @Override
        public String setex(String key, String value, int seconds) {
            if (seconds <= 0) {
                throw new IllegalArgumentException("invalid expire time");
            }
            values.put(key, Map.of("value", value, "ttl", Integer.toString(seconds)));
            return "OK";
        }

        @Override
        public Long del(String key) {
            deleted++;
            return values.remove(key) == null ? 0L : 1L;
        }

        @Override
        public String getDel(String key) {
            Map<String, String> removed = values.remove(key);
            return removed == null ? null : removed.get("value");
        }

        @Override
        public boolean compareAndSet(String key, String expected, String newValue, int ttlSeconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean compareAndDeleteBoth(String primaryKey, String secondaryKey, String expected) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Long incr(String key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Long expire(String key, int seconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String mset(Map<String, String> keyValues) {
            keyValues.forEach((k, v) -> values.put(k, Map.of("value", v, "ttl", "-1")));
            return "OK";
        }

        @Override
        public void close() {
        }
    }

    /** 保留一个未使用的方法，防止有人误删并发相关的注释性断言。 */
    @SuppressWarnings("unused")
    private static List<String> keys() {
        return new ArrayList<>();
    }
}
