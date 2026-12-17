package com.zyd.game.loginserver.ratelimit;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.testsupport.FakeRedisNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * 共享计数与三态限流：窗口不刷新、阈值分档、fail-open、空维度不判。
 */
class RateLimitServiceTest {

    /** 可手动推进的窗口计数器：直接复用 FakeRedisNode 的过期语义。 */
    private final FakeRedisNode redis = new FakeRedisNode();
    private final RedisSharedCounter counter = new RedisSharedCounter(redis);

    @Test
    void incrementCountsWithinWindowAndResetsAfterExpiry() {
        assertEquals(1, counter.increment("d:dev-1", 60));
        assertEquals(2, counter.increment("d:dev-1", 60));
        redis.advanceSeconds(61);
        assertEquals(1, counter.increment("d:dev-1", 60));
    }

    @Test
    void incrementDoesNotRefreshWindowOnLaterHits() {
        counter.increment("d:dev-1", 60);
        redis.advanceSeconds(50);
        counter.increment("d:dev-1", 60);
        // 窗口从第一次自增开始计时：再过 11 秒（共 61 秒）就归零，不会被第二次续期。
        redis.advanceSeconds(11);
        assertEquals(1, counter.increment("d:dev-1", 60));
    }

    @Test
    void incrementUsesNamespacedKey() {
        counter.increment("d:dev-1", 60);
        assertEquals(true, redis.has(RedisSharedCounter.KEY_PREFIX + "d:dev-1"));
    }

    @Test
    void incrementRejectsNonPositiveWindow() {
        assertThrows(IllegalArgumentException.class, () -> counter.increment("d:dev-1", 0));
    }

    @Test
    void decisionWalksAllowChallengeReject() {
        RateLimitService service = new RateLimitService(counter, 60, 2, 4);
        assertEquals(RateLimitDecision.ALLOW, service.check("d:dev-1"));
        assertEquals(RateLimitDecision.ALLOW, service.check("d:dev-1"));
        assertEquals(RateLimitDecision.CHALLENGE, service.check("d:dev-1"));
        assertEquals(RateLimitDecision.CHALLENGE, service.check("d:dev-1"));
        assertEquals(RateLimitDecision.REJECT, service.check("d:dev-1"));
        assertEquals(RateLimitDecision.REJECT, service.check("d:dev-1"));
    }

    @Test
    void dimensionsDoNotShareCounts() {
        RateLimitService service = new RateLimitService(counter, 60, 1, 2);
        assertEquals(RateLimitDecision.ALLOW, service.check("d:dev-1"));
        assertEquals(RateLimitDecision.ALLOW, service.check("d:dev-2"));
        assertEquals(RateLimitDecision.CHALLENGE, service.check("d:dev-1"));
        assertEquals(RateLimitDecision.REJECT, service.check("d:dev-1"));
    }

    @Test
    void blankDimensionIsAlwaysAllowed() {
        RateLimitService service = new RateLimitService(counter, 60, 0, 0);
        assertEquals(RateLimitDecision.ALLOW, service.check(null));
        assertEquals(RateLimitDecision.ALLOW, service.check("  "));
    }

    @Test
    void counterFailureFailsOpen() {
        SharedCounter broken = new SharedCounter() {
            @Override
            public long increment(String key, int windowSeconds) {
                throw new IllegalStateException("redis down");
            }
        };
        RateLimitService service = new RateLimitService(broken, 60, 0, 0);
        assertEquals(RateLimitDecision.ALLOW, service.check("d:dev-1"));
    }

    @Test
    void rejectsIllegalThresholds() {
        assertThrows(IllegalArgumentException.class, () -> new RateLimitService(counter, 0, 1, 1));
        assertThrows(IllegalArgumentException.class, () -> new RateLimitService(counter, 60, 5, 1));
    }
}
