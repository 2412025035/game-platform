package com.zyd.game.loginserver.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.zyd.game.redis.RedisNode;

/**
 * 读镜像的语义：键格式与 GM 侧一致、值损坏或无键视为放行、Redis 故障 fail-open。
 */
class LoginDenyReaderTest {

    private final FakeRedis redis = new FakeRedis();

    private final LoginDenyReader reader = new LoginDenyReader(redis);

    @Test
    void readsUntilFromMirror() {
        redis.values.put("rs:deny:a:42", "1999999");
        assertEquals(1_999_999L, reader.deniedUntilMs("a", "42"));
    }

    @Test
    void missingKeyMeansAllowed() {
        assertEquals(0L, reader.deniedUntilMs("a", "42"));
    }

    @Test
    void corruptedValueMeansAllowed() {
        redis.values.put("rs:deny:a:42", "not-a-number");
        assertEquals(0L, reader.deniedUntilMs("a", "42"));
    }

    @Test
    void redisFailureFailsOpen() {
        redis.fail = true;
        assertEquals(0L, reader.deniedUntilMs("i", "10.0.0.1"));
    }

    @Test
    void keyPrefixMatchesGmSide() {
        // GM 侧 RiskDenyMirror.key(a, 42) = "rs:deny:a:42"：两边常量各写一份，这里钉住。
        redis.values.put("rs:deny:i:10.0.0.1", "5");
        assertEquals(5L, reader.deniedUntilMs("i", "10.0.0.1"));
    }

    /** 只实现 GET；其余命令本类不用。 */
    private static final class FakeRedis implements RedisNode {

        private final Map<String, String> values = new HashMap<>();

        private boolean fail;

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
}
