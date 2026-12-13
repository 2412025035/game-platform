package com.zyd.game.gameserver.user.job;

import java.util.Map;

import org.junit.Test;

import com.zyd.game.redis.RedisNode;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 显式撤销的条件删除语义：不能误删轮换后的新 token。 */
public class SessionRevocationTest {

    @Test
    public void revokeOnlyWhenSessionIndexStillPointsToToken() {
        RecordingRedis redis = new RecordingRedis("new-token");

        assertFalse(SessionHelper.revokeIfCurrent(redis, "si_7", "st_old", "old-token"));
        assertEquals("new-token", redis.sessionValue);
        assertTrue(redis.deletedSecondary == null);

        assertTrue(SessionHelper.revokeIfCurrent(redis, "si_7", "st_new", "new-token"));
        assertEquals("st_new", redis.deletedSecondary);
    }

    @Test
    public void offlineRevocationUsesSharedSessionIndexWithoutUserObject() {
        RecordingRedis redis = new RecordingRedis("offline-token");

        assertTrue(SessionHelper.revokeStoredSession(redis, 7L));
        assertEquals("si_7", redis.comparedPrimary);
        assertEquals("st_offline-token", redis.deletedSecondary);
        assertEquals(null, redis.sessionValue);
    }

    @Test
    public void offlineRevocationWithoutSessionIndexIsANoOp() {
        RecordingRedis redis = new RecordingRedis(null);

        assertFalse(SessionHelper.revokeStoredSession(redis, 7L));
        assertEquals(null, redis.deletedSecondary);
    }

    @Test
    public void offlineRevocationDoesNotDeleteARotatedNewSession() {
        RecordingRedis redis = new RecordingRedis("new-token");

        assertFalse(SessionHelper.revokeIfCurrent(redis, "si_7", "st_old", "old-token"));
        assertEquals("new-token", redis.sessionValue);
        assertEquals(null, redis.deletedSecondary);
    }

    /** 只记录比较参数的轻量替身，不依赖 Redis 或 Zone 单例。 */
    private static final class RecordingRedis implements RedisNode {
        private String sessionValue;
        private String deletedSecondary;
        private String comparedPrimary;

        private RecordingRedis(String sessionValue) {
            this.sessionValue = sessionValue;
        }

        @Override
        public boolean compareAndDeleteBoth(String primaryKey, String secondaryKey, String expected) {
            comparedPrimary = primaryKey;
            if (!expected.equals(sessionValue)) {
                return false;
            }
            sessionValue = null;
            deletedSecondary = secondaryKey;
            return true;
        }

        @Override public String get(String key) { return sessionValue; }
        @Override public String set(String key, String value) { throw unsupported(); }
        @Override public String setex(String key, String value, int seconds) { throw unsupported(); }
        @Override public String getDel(String key) { throw unsupported(); }
        @Override public boolean compareAndSet(String k, String e, String v, int t) { throw unsupported(); }
        @Override public Long del(String key) { throw unsupported(); }
        @Override public Long incr(String key) { throw unsupported(); }
        @Override public Long expire(String key, int seconds) { throw unsupported(); }
        @Override public String mset(Map<String, String> keyValues) { throw unsupported(); }
        @Override public void close() { }

        private static UnsupportedOperationException unsupported() {
            return new UnsupportedOperationException("本用例只需要 compareAndDeleteBoth");
        }
    }
}
