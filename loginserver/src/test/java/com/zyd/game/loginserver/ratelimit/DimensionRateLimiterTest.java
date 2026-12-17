package com.zyd.game.loginserver.ratelimit;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 维度限流：空键不判、维度互相独立、按时间补充、容量上限的淘汰。
 */
class DimensionRateLimiterTest {

    private final AtomicLong now = new AtomicLong(0L);

    @Test
    void blankKeyIsNeverLimited() {
        DimensionRateLimiter limiter = new DimensionRateLimiter(1, 10, now::get);
        for (int i = 0; i < 100; i++) {
            assertTrue(limiter.tryAcquire(null), "拿不到设备时不能把所有人塞进一个桶");
            assertTrue(limiter.tryAcquire("  "));
        }
        assertEquals(0, limiter.trackedKeys(), "空键不建桶");
    }

    @Test
    void deviceAndAccountAreIndependent() {
        DimensionRateLimiter limiter = new DimensionRateLimiter(1, 100, now::get);
        String device = DimensionRateLimiter.key(DimensionRateLimiter.DEVICE, "dev-1");
        String account = DimensionRateLimiter.key(DimensionRateLimiter.ACCOUNT, "acc-1");

        assertTrue(limiter.tryAcquire(device));
        assertFalse(limiter.tryAcquire(device), "同一设备桶耗尽");
        assertTrue(limiter.tryAcquire(account), "账号维度不受设备桶影响");
    }

    @Test
    void prefixKeepsDimensionsApart() {
        DimensionRateLimiter limiter = new DimensionRateLimiter(1, 100, now::get);
        assertTrue(limiter.tryAcquire(DimensionRateLimiter.key(DimensionRateLimiter.DEVICE, "x")));
        assertTrue(limiter.tryAcquire(DimensionRateLimiter.key(DimensionRateLimiter.ACCOUNT, "x")),
                "相同的值在不同维度下是不同的桶");
    }

    @Test
    void refillsWithTime() {
        DimensionRateLimiter limiter = new DimensionRateLimiter(2, 100, now::get);
        String key = DimensionRateLimiter.key(DimensionRateLimiter.DEVICE, "d");
        assertTrue(limiter.tryAcquire(key));
        assertTrue(limiter.tryAcquire(key));
        assertFalse(limiter.tryAcquire(key));

        now.addAndGet(500_000_000L); // 0.5 秒 → 补 1 个
        assertTrue(limiter.tryAcquire(key));
    }

    @Test
    void evictsLeastRecentlyUsedBeyondCapacity() {
        DimensionRateLimiter limiter = new DimensionRateLimiter(1, 2, now::get);
        limiter.tryAcquire("k1");
        limiter.tryAcquire("k2");
        limiter.tryAcquire("k3"); // 淘汰 k1

        assertEquals(2, limiter.trackedKeys());
        assertTrue(limiter.tryAcquire("k1"), "被淘汰的键重新从满桶开始");
    }

    @Test
    void keyReturnsNullForBlankValue() {
        assertNull(DimensionRateLimiter.key(DimensionRateLimiter.DEVICE, null));
        assertNull(DimensionRateLimiter.key(DimensionRateLimiter.DEVICE, "  "));
        assertEquals("d:dev", DimensionRateLimiter.key(DimensionRateLimiter.DEVICE, " dev "));
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new DimensionRateLimiter(0, 10, now::get));
        assertThrows(IllegalArgumentException.class, () -> new DimensionRateLimiter(1, 0, now::get));
    }
}
