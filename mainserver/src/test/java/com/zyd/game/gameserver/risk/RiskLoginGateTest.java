package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.After;
import org.junit.Test;

import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskLevel;

/**
 * 登录准入：拒绝镜像、封禁档位、读取失败放行（网关已严格准入）。
 */
public class RiskLoginGateTest {

    @After
    public void reset() {
        RiskRuntime.reset();
    }

    /** 只实现 get 的内存 Redis。 */
    private static final class FakeRedis implements RedisNode {
        final Map<String, String> values = new HashMap<>();
        boolean fail;

        @Override
        public String get(String key) {
            if (fail) {
                throw new IllegalStateException("redis down");
            }
            return values.get(key);
        }

        @Override
        public String set(String key, String value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String setex(String key, String value, int seconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getDel(String key) {
            throw new UnsupportedOperationException();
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
        public Long del(String key) {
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
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
        }
    }

    /** 区服是多方法接口：只实现 getRedisNode。 */
    private static RedisNode redisFor(RedisNode redis) {
        return redis;
    }

    @Test
    public void denyMirrorForUserBlocksLogin() {
        FakeRedis redis = new FakeRedis();
        redis.values.put("rs:deny:u:7", Long.toString(Long.MAX_VALUE));
        assertTrue(RiskLoginGate.denied(redisFor(redis), 7L, "1.2.3.4"));
    }

    @Test
    public void expiredDenyDoesNotBlock() {
        FakeRedis redis = new FakeRedis();
        redis.values.put("rs:deny:u:7", "1");
        assertFalse(RiskLoginGate.denied(redisFor(redis), 7L, null));
    }

    @Test
    public void denyMirrorForIpBlocksLogin() {
        FakeRedis redis = new FakeRedis();
        redis.values.put("rs:deny:i:1.2.3.4", Long.toString(Long.MAX_VALUE));
        assertTrue(RiskLoginGate.denied(redisFor(redis), 7L, "1.2.3.4"));
        assertFalse("别的 IP 不受影响", RiskLoginGate.denied(redisFor(redis), 7L, "5.6.7.8"));
    }

    @Test
    public void l6SnapshotLevelBlocksLogin() {
        RiskRuntime.apply(new com.zyd.game.risk.RiskSnapshot(java.util.Set.of(),
                com.zyd.game.risk.RiskWhitelist.EMPTY,
                Map.of(new com.zyd.game.risk.EntityKey("u", "7"), RiskLevel.L6_BAN)));
        assertTrue(RiskLoginGate.denied((RedisNode) null, 7L, null));
        assertFalse(RiskLoginGate.denied((RedisNode) null, 8L, null));
    }

    @Test
    public void l4SnapshotLevelDoesNotBlockLogin() {
        RiskRuntime.apply(new com.zyd.game.risk.RiskSnapshot(java.util.Set.of(),
                com.zyd.game.risk.RiskWhitelist.EMPTY,
                Map.of(new com.zyd.game.risk.EntityKey("u", "7"), RiskLevel.L4_CHALLENGE)));
        assertFalse("L4 是挑战，不是拒绝", RiskLoginGate.denied((RedisNode) null, 7L, null));
    }

    @Test
    public void redisFailureReleases() {
        FakeRedis redis = new FakeRedis();
        redis.fail = true;
        assertFalse(RiskLoginGate.denied(redisFor(redis), 7L, "1.2.3.4"));
    }
}
