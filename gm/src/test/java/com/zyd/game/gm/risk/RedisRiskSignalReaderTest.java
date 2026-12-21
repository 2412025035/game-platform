package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.zyd.game.redis.RedisNode;
import com.zyd.game.risk.RiskEntitySignal;

/**
 * 决策面读取端：按来源读多个键并合并，旧窗口丢弃，坏值跳过。
 */
class RedisRiskSignalReaderTest {

    /** 只实现读；其余命令不用。 */
    private static final class FakeRedis implements RedisNode {
        final Map<String, String> values = new HashMap<>();

        @Override public String get(String key) { return values.get(key); }
        @Override public String set(String key, String value) { throw new UnsupportedOperationException(); }
        @Override public String setex(String key, String value, int seconds) { throw new UnsupportedOperationException(); }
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
    void mergesKnownSourcesAndSkipsBrokenValues() {
        FakeRedis redis = new FakeRedis();
        RiskEntitySignal game = new RiskEntitySignal("u", "1", "gs", 100L, 0, 0, 40, 0, 3, 25, "BASIC");
        RiskEntitySignal login = new RiskEntitySignal("u", "1", "ls", 100L, 0, 5, 0, 0, 0, -1, "TRUSTED");
        redis.values.put(game.key(), game.encode());
        redis.values.put(login.key(), login.encode());
        redis.values.put(RiskEntitySignal.key("u", "1", "gm"), "broken-without-equals");

        RiskEntitySignal merged = new RedisRiskSignalReader(redis).read("u", "1").orElseThrow();

        assertEquals(40L, merged.throttleHits());
        assertEquals(5L, merged.loginFailures());
        assertEquals(25L, merged.minIntervalMs());
        assertEquals("TRUSTED", merged.trustTier());
    }

    @Test
    void unknownSourceIsNotRead() {
        FakeRedis redis = new FakeRedis();
        RiskEntitySignal other = new RiskEntitySignal("u", "1", "other", 100L, 0, 0, 99, 0, 0, -1, "BASIC");
        redis.values.put(other.key(), other.encode());
        RiskEntitySignal fresh = new RiskEntitySignal("u", "1", "gs", 100L, 0, 0, 0, 0, 0, -1, "BASIC");
        redis.values.put(fresh.key(), fresh.encode());

        RiskEntitySignal merged = new RedisRiskSignalReader(redis, null, java.util.List.of("gs"))
                .read("u", "1").orElseThrow();

        // 未配置的来源不会被读：只有 gs 的贡献。
        assertEquals(0L, merged.throttleHits());
    }

    @Test
    void malformedValueIsSkipped() {
        FakeRedis redis = new FakeRedis();
        redis.values.put(RiskEntitySignal.key("u", "7", "gs"),
                "window=1 accounts=12 loginFail=0 throttled=12 gateRejected=0 maxRepeat=0 minInterval=-1 trust=BASIC extra=1");

        Optional<RiskEntitySignal> signal = new RedisRiskSignalReader(redis).read("u", "7");

        // 严格解码：多一个未知字段视为损坏，不让半懂的数据进决策。
        assertEquals(Optional.empty(), signal);
    }

    @Test
    void productIsPartOfTheKey() {
        FakeRedis redis = new FakeRedis();
        RiskEntitySignal underTestGame = new RiskEntitySignal("u", "1", "gs", 100L, 0, 0, 40, 0, 0, -1, "BASIC");
        redis.values.put(RiskEntitySignal.key("testgame", "u", "1", "gs"), underTestGame.encode());
        redis.values.put(RiskEntitySignal.key("othergame", "u", "1", "gs"),
                new RiskEntitySignal("u", "1", "gs", 100L, 0, 0, 99, 0, 0, -1, "BASIC").encode());

        RiskEntitySignal merged = new RedisRiskSignalReader(redis, "testgame",
                java.util.List.of("gs")).read("u", "1").orElseThrow();

        // 另一个产品的同名实体不会被读进来。
        assertEquals(40L, merged.throttleHits());
    }
}
