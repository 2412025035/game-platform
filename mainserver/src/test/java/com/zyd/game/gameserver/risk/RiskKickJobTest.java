package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.util.HashMap;
import java.util.Map;

import org.junit.After;
import org.junit.Test;

import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSnapshot;
import com.zyd.game.risk.RiskWhitelist;

/**
 * 封禁踢人：什么情况该踢、不该踢时返回空原因、脏值与过期值都不踢。
 *
 * <p>本用例只测「判定」，不测真实的踢人链路（那要在线玩家表与跨节点投递）：
 * 踢人的副作用由 {@code UserCallDispatcher} 自己的用例覆盖。
 */
public class RiskKickJobTest {

    @After
    public void reset() {
        RiskRuntime.reset();
    }

    private static final class FakeRedis implements RedisNode {
        final Map<String, String> values = new HashMap<>();

        @Override
        public String get(String key) {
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

    private final FakeRedis redis = new FakeRedis();
    private final RiskKickJob job = new RiskKickJob(() -> 1_000L);

    @Test
    public void normalUserIsNotKicked() {
        assertNull(job.reasonToKick(redis, 7L, 1_000L));
    }

    @Test
    public void l6SnapshotLevelIsKicked() {
        RiskRuntime.apply(new RiskSnapshot(java.util.Set.of(), RiskWhitelist.EMPTY,
                Map.of(new com.zyd.game.risk.EntityKey("u", "7"), RiskLevel.L6_BAN)));
        assertEquals("l6:L6_BAN", job.reasonToKick(redis, 7L, 1_000L));
    }

    @Test
    public void l5SnapshotLevelIsNotKicked() {
        RiskRuntime.apply(new RiskSnapshot(java.util.Set.of(), RiskWhitelist.EMPTY,
                Map.of(new com.zyd.game.risk.EntityKey("u", "7"), RiskLevel.L5_REVIEW)));
        assertNull("L5 送审不等于封禁", job.reasonToKick(redis, 7L, 1_000L));
    }

    @Test
    public void activeDenyIsKicked() {
        redis.values.put("rs:deny:u:7", "2000");
        assertEquals("deny:2000", job.reasonToKick(redis, 7L, 1_000L));
    }

    @Test
    public void expiredDenyIsNotKicked() {
        redis.values.put("rs:deny:u:7", "999");
        assertNull(job.reasonToKick(redis, 7L, 1_000L));
    }

    @Test
    public void corruptedDenyIsNotKicked() {
        redis.values.put("rs:deny:u:7", "not-a-number");
        assertNull(job.reasonToKick(redis, 7L, 1_000L));
    }
}
