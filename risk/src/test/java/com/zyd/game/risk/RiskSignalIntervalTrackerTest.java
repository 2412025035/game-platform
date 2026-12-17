package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import com.zyd.game.risk.RiskSignalIntervalTracker;

/** 间隔跟踪：首条无间隔、之后是差值、容量上限按最久未使用淘汰、时钟回拨不出负数。 */
public class RiskSignalIntervalTrackerTest {

    @Test
    public void firstSightingHasNoInterval() {
        RiskSignalIntervalTracker tracker = new RiskSignalIntervalTracker(10);
        RiskSignalIntervalTracker.Sample first = tracker.record(1L, "a", 1_000L);
        assertEquals(-1L, first.intervalMs());
        assertEquals(1L, first.count());
    }

    @Test
    public void intervalIsDifferenceFromPreviousSameKey() {
        RiskSignalIntervalTracker tracker = new RiskSignalIntervalTracker(10);
        tracker.record(1L, "a", 1_000L);
        tracker.record(1L, "a", 1_500L);
        RiskSignalIntervalTracker.Sample sample = tracker.record(1L, "a", 1_800L);
        assertEquals(300L, sample.intervalMs());
        assertEquals(3L, sample.count());
    }

    @Test
    public void keysAreIndependentPerUserAndCommand() {
        RiskSignalIntervalTracker tracker = new RiskSignalIntervalTracker(10);
        tracker.record(1L, "a", 1_000L);
        // 不同用户 / 不同指令都是新键：首条没有间隔。
        assertEquals(-1L, tracker.record(2L, "a", 1_100L).intervalMs());
        assertEquals(-1L, tracker.record(1L, "b", 1_200L).intervalMs());
    }

    @Test
    public void clockGoingBackwardsNeverYieldsNegativeInterval() {
        RiskSignalIntervalTracker tracker = new RiskSignalIntervalTracker(10);
        tracker.record(1L, "a", 5_000L);
        assertEquals(0L, tracker.record(1L, "a", 4_000L).intervalMs());
    }

    @Test
    public void evictsLeastRecentlyUsedBeyondCapacity() {
        RiskSignalIntervalTracker tracker = new RiskSignalIntervalTracker(2);
        tracker.record(1L, "a", 1L);
        tracker.record(1L, "b", 2L);
        // 访问 a：它变成最近使用，b 成为最久未使用。
        tracker.record(1L, "a", 3L);
        tracker.record(1L, "c", 4L);
        assertEquals(2, tracker.trackedKeys());
        // b 被淘汰：下一次是首条。
        assertEquals(-1L, tracker.record(1L, "b", 5L).intervalMs());
        assertTrue(tracker.trackedKeys() <= 2);
    }

    @Test(expected = IllegalArgumentException.class)
    public void capacityMustBePositive() {
        new RiskSignalIntervalTracker(0);
    }
}
