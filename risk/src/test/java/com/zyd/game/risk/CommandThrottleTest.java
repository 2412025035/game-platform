package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;
import com.zyd.game.risk.CommandThrottle;
import com.zyd.game.risk.ThrottleRule;

/**
 * 令牌桶：突发上限、按时间补充、键互相独立、容量上限的淘汰、规则变更即时生效。
 */
public class CommandThrottleTest {

    private final AtomicLong now = new AtomicLong(0L);

    private static ThrottleRule rule(int capacity, double refill) {
        return new ThrottleRule(capacity, refill);
    }

    @Test
    public void allowsBurstUpToCapacityThenRejects() {
        CommandThrottle throttle = new CommandThrottle(100, now::get);
        ThrottleRule rule = rule(5, 5.0);
        for (int i = 0; i < 5; i++) {
            assertTrue("第 " + (i + 1) + " 次应在桶容量内", throttle.tryAcquire(1L, "march", rule));
        }
        assertFalse("桶空了必须拒绝", throttle.tryAcquire(1L, "march", rule));

        now.addAndGet(1_000_000_000L); // 1 秒 → 补 5 个
        assertTrue(throttle.tryAcquire(1L, "march", rule));
    }

    @Test
    public void keysAreIndependent() {
        CommandThrottle throttle = new CommandThrottle(100, now::get);
        ThrottleRule rule = rule(1, 1.0);
        assertTrue(throttle.tryAcquire(1L, "march", rule));
        assertFalse(throttle.tryAcquire(1L, "march", rule));
        assertTrue("同一玩家的另一条指令不受影响", throttle.tryAcquire(1L, "trade", rule));
        assertTrue("另一个玩家不受影响", throttle.tryAcquire(2L, "march", rule));
    }

    @Test
    public void tighterRuleCapsRefillImmediately() {
        CommandThrottle throttle = new CommandThrottle(100, now::get);
        assertTrue(throttle.tryAcquire(1L, "march", rule(10, 10.0)));
        // 风险升级：容量降到 1。已攒的令牌被截断到新容量，再取一次就耗尽。
        ThrottleRule tight = rule(1, 1.0);
        assertTrue(throttle.tryAcquire(1L, "march", tight));
        assertFalse(throttle.tryAcquire(1L, "march", tight));
    }

    @Test
    public void evictsLeastRecentlyUsedBeyondCapacity() {
        CommandThrottle throttle = new CommandThrottle(2, now::get);
        ThrottleRule rule = rule(1, 1.0);
        throttle.tryAcquire(1L, "a", rule);
        throttle.tryAcquire(2L, "a", rule);
        throttle.tryAcquire(3L, "a", rule); // 淘汰最久未用的 1|a

        assertEquals(2, throttle.trackedKeys());
        assertTrue("被淘汰的键重新从满桶开始", throttle.tryAcquire(1L, "a", rule));
    }

    @Test
    public void rejectsInvalidMaxKeys() {
        assertThrows(IllegalArgumentException.class, () -> new CommandThrottle(0, now::get));
    }
}
