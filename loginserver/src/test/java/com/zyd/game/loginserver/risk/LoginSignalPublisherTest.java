package com.zyd.game.loginserver.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskEntitySignal;

/**
 * 登录服信号发布器：来源 ls、两个维度、fail-open。
 */
class LoginSignalPublisherTest {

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
    void publishesAccountAndIpWithSourceAndWindow() {
        FakeRedis redis = new FakeRedis();
        LoginSignalPublisher publisher = new LoginSignalPublisher(redis, 300);

        publisher.publish(1001, "10.0.0.1", 3, "TRUSTED", 1_700_000_000_000L);

        String accountKey = RiskEntitySignal.key("a", "1001", "ls");
        RiskEntitySignal account = RiskEntitySignal.fromKeyValue(accountKey, redis.values.get(accountKey));
        assertEquals(3L, account.accountCount());
        assertEquals("TRUSTED", account.trustTier());
        assertEquals(1_700_000_000_000L, account.windowMs());
        assertEquals(Integer.valueOf(300), redis.ttls.get(accountKey));

        String ipKey = RiskEntitySignal.key("i", "10.0.0.1", "ls");
        RiskEntitySignal ip = RiskEntitySignal.fromKeyValue(ipKey, redis.values.get(ipKey));
        assertEquals(3L, ip.accountCount());
    }

    @Test
    void blankIpAndUnknownTrustFallBack() {
        FakeRedis redis = new FakeRedis();
        new LoginSignalPublisher(redis).publish(7, "  ", 0, null, 100L);

        String accountKey = RiskEntitySignal.key("a", "7", "ls");
        assertEquals("BASIC", RiskEntitySignal.fromKeyValue(accountKey, redis.values.get(accountKey)).trustTier());
        assertEquals(1, redis.values.size());
    }

    @Test
    void failuresAreCountedNotThrown() {
        FakeRedis redis = new FakeRedis();
        redis.fail = true;
        LoginSignalPublisher publisher = new LoginSignalPublisher(redis);

        publisher.publish(1, "1.2.3.4", 1, "BASIC", 1L);

        assertEquals(2L, publisher.failures());
        assertTrue(redis.values.isEmpty());
    }
}
