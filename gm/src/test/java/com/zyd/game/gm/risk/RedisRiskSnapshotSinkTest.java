package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.Test;

import com.zyd.game.risk.RiskSnapshot;
import com.zyd.game.risk.RiskSnapshotCodec;

/**
 * 快照发布：只发 L1..L4、玩家维度双写、整份替换、TTL 生效、失败不影响流水。
 */
class RedisRiskSnapshotSinkTest {

    private final FakeRedis redis = new FakeRedis();

    private final RedisRiskSnapshotSink sink = new RedisRiskSnapshotSink(redis, "zone-a");

    private static RiskDecision decision(EntityType type, String id, RiskLevel level) {
        return new RiskDecision(type, id, level, List.of("rule"), null, "accounts=1");
    }

    @Test
    void publishesOnlyRuntimeLevels() {
        sink.publish(List.of(
                decision(EntityType.ACCOUNT, "42", RiskLevel.L4),
                decision(EntityType.DEVICE, "fp-1", RiskLevel.L2),
                decision(EntityType.USER, "7", RiskLevel.L3),
                decision(EntityType.ACCOUNT, "43", RiskLevel.L5),
                decision(EntityType.ACCOUNT, "44", RiskLevel.L0)), 1_000L);

        RiskSnapshot snapshot = RiskSnapshotCodec.decode(redis.get("risk:snapshot:zone-a"));
        assertEquals(com.zyd.game.risk.RiskLevel.L4_CHALLENGE, snapshot.levelOf("a", "42"));
        assertEquals(com.zyd.game.risk.RiskLevel.L2_THROTTLE, snapshot.levelOf("d", "fp-1"));
        assertEquals(com.zyd.game.risk.RiskLevel.L0_NORMAL, snapshot.levelOf("a", "43"),
                "L5 只进审核队列，不下发运行期");
        assertEquals(com.zyd.game.risk.RiskLevel.L0_NORMAL, snapshot.levelOf("a", "44"));
    }

    @Test
    void numericUserIsPublishedAsUserEntityOnly() {
        sink.publish(List.of(decision(EntityType.USER, "7", RiskLevel.L3)), 1_000L);

        String text = redis.get("risk:snapshot:zone-a");
        assertTrue(text.contains("entity=u:7:L3_RESTRICT_FEATURE"), "玩家维度只写 entity=u 行：" + text);
        assertTrue(!text.contains("level="), "不再写 v1 的 level= 行");
        RiskSnapshot snapshot = RiskSnapshotCodec.decode(text);
        assertEquals(com.zyd.game.risk.RiskLevel.L3_RESTRICT_FEATURE, snapshot.levelOf(7L));
        assertEquals(com.zyd.game.risk.RiskLevel.L3_RESTRICT_FEATURE, snapshot.levelOf("u", "7"));
    }

    @Test
    void nonNumericUserIsEntityOnly() {
        sink.publish(List.of(decision(EntityType.USER, "not-a-number", RiskLevel.L2)), 1_000L);

        RiskSnapshot snapshot = RiskSnapshotCodec.decode(redis.get("risk:snapshot:zone-a"));
        assertEquals(com.zyd.game.risk.RiskLevel.L2_THROTTLE, snapshot.levelOf("u", "not-a-number"));
        assertEquals(1, snapshot.entityLevels().size());
    }

    @Test
    void eachRoundReplacesTheWholeSnapshot() {
        sink.publish(List.of(decision(EntityType.ACCOUNT, "42", RiskLevel.L4)), 1_000L);
        sink.publish(List.of(decision(EntityType.ACCOUNT, "43", RiskLevel.L2)), 2_000L);

        RiskSnapshot snapshot = RiskSnapshotCodec.decode(redis.get("risk:snapshot:zone-a"));
        assertEquals(com.zyd.game.risk.RiskLevel.L0_NORMAL, snapshot.levelOf("a", "42"), "旧实体消失即回到 L0");
        assertEquals(com.zyd.game.risk.RiskLevel.L2_THROTTLE, snapshot.levelOf("a", "43"));
    }

    @Test
    void ttlIsApplied() {
        sink.publish(List.of(decision(EntityType.ACCOUNT, "42", RiskLevel.L4)), 1_000L);
        assertEquals("300", redis.values.get("risk:snapshot:zone-a").get("ttl"));
    }

    @Test
    void blankGroupFallsBackToDefault() {
        assertEquals("risk:snapshot:default", new RedisRiskSnapshotSink(redis, " ").key());
    }

    @Test
    void nonPositiveTtlIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new RedisRiskSnapshotSink(redis, "g", 0));
    }

    /** 只实现 SETEX / GET；ttl 必须为正与真实 Redis 一致。 */
    private static final class FakeRedis implements com.zyd.game.redis.RedisNode {

        private final Map<String, Map<String, String>> values = new ConcurrentHashMap<>();

        @Override
        public String get(String key) {
            Map<String, String> entry = values.get(key);
            return entry == null ? null : entry.get("value");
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
        public String set(String key, String value) {
            values.put(key, Map.of("value", value, "ttl", "-1"));
            return "OK";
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
