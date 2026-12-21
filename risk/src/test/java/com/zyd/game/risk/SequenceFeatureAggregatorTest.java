package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

/** 序列聚合：窗口过期、每人上限、玩家上限与逐指令特征。 */
public class SequenceFeatureAggregatorTest {

    private final AtomicLong now = new AtomicLong(1_000_000);

    private SequenceFeatureAggregator aggregator(int windowMs, int perPlayer, int players) {
        return new SequenceFeatureAggregator(windowMs, perPlayer, players, now::get);
    }

    private void feed(SequenceFeatureAggregator aggregator, long userId, String cmd, int times, long stepMs) {
        for (int i = 0; i < times; i++) {
            aggregator.onFact(userId, cmd, -1, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
            now.addAndGet(stepMs);
        }
    }

    @Test
    public void regularCommandLooksMachineLike() {
        SequenceFeatureAggregator aggregator = aggregator(60_000, 60, 10);
        feed(aggregator, 1, "march", 10, 1000);
        assertTrue("恒定 1s 节奏应接近 1：" + aggregator.maxLikeness(1, now.get()),
                aggregator.maxLikeness(1, now.get()) > 0.9);
    }

    @Test
    public void irregularCommandLooksHumanLike() {
        SequenceFeatureAggregator aggregator = aggregator(60_000, 60, 10);
        long[] steps = {700, 1600, 600, 1200, 300, 2100, 900, 400, 1800};
        for (long step : steps) {
            aggregator.onFact(1, "march", -1, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
            now.addAndGet(step);
        }
        assertTrue("抖动节奏不应接近 1：" + aggregator.maxLikeness(1, now.get()),
                aggregator.maxLikeness(1, now.get()) < 0.75);
    }

    @Test
    public void eventsOutsideWindowAreDropped() {
        SequenceFeatureAggregator aggregator = aggregator(10_000, 60, 10);
        feed(aggregator, 1, "march", 5, 1000);
        now.addAndGet(60_000);
        assertTrue(aggregator.featuresOf(1, now.get()).isEmpty());
        assertEquals(0, aggregator.maxLikeness(1, now.get()), 0);
    }

    @Test
    public void perPlayerLimitKeepsLatestEvents() {
        SequenceFeatureAggregator aggregator = aggregator(60_000, 3, 10);
        feed(aggregator, 1, "march", 10, 1000);
        // 只保留最近 3 条：两个间隔。
        assertEquals(3, aggregator.featuresOf(1, now.get()).get("march").count());
    }

    @Test
    public void playerLimitEvictsLeastRecentlyUsed() {
        SequenceFeatureAggregator aggregator = aggregator(60_000, 60, 2);
        feed(aggregator, 1, "a", 2, 100);
        feed(aggregator, 2, "a", 2, 100);
        feed(aggregator, 3, "a", 2, 100);
        assertEquals(2, aggregator.trackedPlayers());
        assertTrue(aggregator.featuresOf(1, now.get()).isEmpty());
        assertTrue(!aggregator.featuresOf(3, now.get()).isEmpty());
    }

    @Test
    public void commandTypesAreTrackedSeparately() {
        SequenceFeatureAggregator aggregator = aggregator(60_000, 60, 10);
        feed(aggregator, 1, "march", 5, 1000);
        feed(aggregator, 1, "build", 5, 500);
        java.util.Map<String, CommandSequenceFeatures.Features> features = aggregator.featuresOf(1, now.get());
        assertEquals(5, features.get("march").count());
        assertEquals(5, features.get("build").count());
    }

    @Test
    public void invalidFactsAreIgnored() {
        SequenceFeatureAggregator aggregator = aggregator(60_000, 60, 10);
        aggregator.onFact(0, "march", -1, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
        aggregator.onFact(1, " ", -1, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
        assertEquals(0, aggregator.trackedPlayers());
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsTooSmallPerPlayerLimit() {
        aggregator(60_000, 2, 10);
    }
}
