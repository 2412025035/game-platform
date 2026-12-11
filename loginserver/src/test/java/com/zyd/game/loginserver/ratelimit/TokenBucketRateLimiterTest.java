package com.zyd.game.loginserver.ratelimit;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 令牌桶：突发上限、按时间补充、地址互相独立、容量上限的淘汰。
 */
class TokenBucketRateLimiterTest {

    private final AtomicLong now = new AtomicLong(0L);

    @Test
    void allowsBurstUpToCapacityThenRejects() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(5, 100, now::get);

        for (int i = 0; i < 5; i++) {
            assertTrue(limiter.tryAcquire("1.2.3.4"), "第 " + (i + 1) + " 次应在桶容量内");
        }
        assertFalse(limiter.tryAcquire("1.2.3.4"), "桶空了必须拒绝");

        now.addAndGet(1_000_000_000L); // 1 秒 → 补 5 个
        assertTrue(limiter.tryAcquire("1.2.3.4"));
    }

    @Test
    void refillsProportionallyToElapsedTime() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(2, 100, now::get);
        assertTrue(limiter.tryAcquire("a"));
        assertTrue(limiter.tryAcquire("a"));
        assertFalse(limiter.tryAcquire("a"));

        now.addAndGet(500_000_000L); // 0.5 秒 → 补 1 个
        assertTrue(limiter.tryAcquire("a"));
        assertFalse(limiter.tryAcquire("a"));
    }

    @Test
    void addressesAreIndependent() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 100, now::get);
        assertTrue(limiter.tryAcquire("a"));
        assertFalse(limiter.tryAcquire("a"));
        assertTrue(limiter.tryAcquire("b"), "一个地址耗尽不能影响另一个");
    }

    @Test
    void evictsLeastRecentlyUsedBeyondCapacity() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 2, now::get);
        limiter.tryAcquire("a");
        limiter.tryAcquire("b");
        limiter.tryAcquire("c"); // 淘汰最久未用的 a

        assertEquals(2, limiter.trackedClients());
        assertTrue(limiter.tryAcquire("a"), "被淘汰的地址重新从满桶开始");
    }

    @Test
    void blankClientCountsAsUnknown() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(1, 10, now::get);
        assertTrue(limiter.tryAcquire(null));
        assertFalse(limiter.tryAcquire("  "), "空白与 null 是同一个桶");
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new TokenBucketRateLimiter(0, 10, now::get));
        assertThrows(IllegalArgumentException.class, () -> new TokenBucketRateLimiter(1, 0, now::get));
    }
}
