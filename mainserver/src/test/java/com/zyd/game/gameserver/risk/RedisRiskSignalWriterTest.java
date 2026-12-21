package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertEquals;

import java.util.HashMap;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskEntitySignal;

/**
 * 决策面信号写入端：覆盖写 + TTL，失败只计数不影响调用方。
 */
public class RedisRiskSignalWriterTest {

    /** 只实现本用例用到的命令；其余抛 {@link UnsupportedOperationException}。 */
    private static final class FakeRedis implements RedisNode {
        final Map<String, String> values = new HashMap<>();
        final Map<String, Integer> ttls = new HashMap<>();
        boolean fail;

        @Override
        public String setex(String key, String value, int seconds) {
            if (fail) {
                throw new IllegalStateException("redis down");
            }
            values.put(key, value);
            ttls.put(key, seconds);
            return "OK";
        }

        // -------------------- 未用到的命令
        @Override public String get(String key) { return values.get(key); }
        @Override public String set(String key, String value) { throw new UnsupportedOperationException(); }
        @Override public String getDel(String key) { throw new UnsupportedOperationException(); }
        @Override public boolean compareAndSet(String key, String expected, String newValue, int ttlSeconds) { throw new UnsupportedOperationException(); }
        @Override public boolean compareAndDeleteBoth(String primaryKey, String secondaryKey, String expected) { throw new UnsupportedOperationException(); }
        @Override public Long del(String key) { throw new UnsupportedOperationException(); }
        @Override public Long incr(String key) { throw new UnsupportedOperationException(); }
        @Override public Long expire(String key, int seconds) { throw new UnsupportedOperationException(); }
        @Override public String mset(Map<String, String> keyValues) { throw new UnsupportedOperationException(); }
        @Override public void close() { }
    }

    @Test
    public void writesWithTtlAndOverwritesPreviousWindow() {
        FakeRedis redis = new FakeRedis();
        RedisRiskSignalWriter writer = new RedisRiskSignalWriter(redis, 120);

        writer.write(new RiskEntitySignal("u", "1001", "gs", 1L, 0, 0, 40, 0, 0, -1, "BASIC"));
        writer.write(new RiskEntitySignal("u", "1001", "gs", 2L, 0, 0, 5, 0, 0, -1, "BASIC"));

        String key = RiskEntitySignal.key("u", "1001", "gs");
        // 覆盖写：读到的是最新窗口，不是累加。
        assertEquals(5L, RiskEntitySignal.fromKeyValue(key, redis.values.get(key)).throttleHits());
        assertEquals(Integer.valueOf(120), redis.ttls.get(key));
    }

    @Test
    public void failuresAreCountedNotThrown() {
        FakeRedis redis = new FakeRedis();
        redis.fail = true;
        RedisRiskSignalWriter writer = new RedisRiskSignalWriter(redis);

        writer.write(new RiskEntitySignal("u", "1", "gs", 1L, 0, 0, 1, 0, 0, -1, "BASIC"));

        assertEquals(1L, writer.failures());
    }

    @Test(expected = IllegalArgumentException.class)
    public void nullRedisIsRejected() {
        new RedisRiskSignalWriter(null);
    }

    @Test(expected = IllegalArgumentException.class)
    public void nonPositiveTtlIsRejected() {
        new RedisRiskSignalWriter(new FakeRedis(), 0);
    }
}
