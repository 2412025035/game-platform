package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import com.zyd.game.risk.RiskFactAggregator;
import com.zyd.game.risk.RiskFacts;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSignalResult;

/** 聚合器：计数、窗口滚动、周期性连击、容量上限。 */
public class RiskFactAggregatorTest {

    private static RiskFactAggregator aggregator(long windowMs, int maxKeys) {
        return new RiskFactAggregator(windowMs, maxKeys);
    }

    @Test
    public void countsResultsAndIntervals() {
        RiskFactAggregator aggregator = aggregator(60_000, 100);
        aggregator.onFact(1L, "x", -1, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
        aggregator.onFact(1L, "x", 100, RiskLevel.L2_THROTTLE, RiskSignalResult.THROTTLED);
        aggregator.onFact(1L, "x", 300, RiskLevel.L3_RESTRICT_FEATURE, RiskSignalResult.GATE_REJECTED);

        RiskFacts facts = aggregator.factsOf(1L, System.currentTimeMillis());
        assertEquals(3, facts.total());
        assertEquals(1, facts.throttled());
        assertEquals(1, facts.gateRejected());
        assertEquals(100, facts.minIntervalMs());
    }

    @Test
    public void periodicIntervalsRaiseRepeat() {
        RiskFactAggregator aggregator = aggregator(60_000, 100);
        aggregator.onFact(1L, "march", 1000, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
        for (int i = 0; i < 5; i++) {
            // 间隔几乎恒定：脚本特征。
            aggregator.onFact(1L, "march", 1000, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
        }
        RiskFacts facts = aggregator.factsOf(1L, System.currentTimeMillis());
        assertTrue("恒定间隔应形成连击：" + facts.maxRepeat(), facts.maxRepeat() >= 5);
    }

    @Test
    public void irregularIntervalsDoNotRaiseRepeat() {
        RiskFactAggregator aggregator = aggregator(60_000, 100);
        long[] intervals = {120, 900, 40, 3000, 75};
        for (long interval : intervals) {
            aggregator.onFact(1L, "x", interval, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
        }
        RiskFacts facts = aggregator.factsOf(1L, System.currentTimeMillis());
        assertTrue("人类间隔高方差：" + facts.maxRepeat(), facts.maxRepeat() <= 2);
    }

    @Test
    public void expiredWindowReadsAsEmpty() {
        RiskFactAggregator aggregator = aggregator(1000, 100);
        aggregator.onFact(1L, "x", 50, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
        RiskFacts later = aggregator.factsOf(1L, System.currentTimeMillis() + 5000);
        assertEquals("窗口过期后旧劣迹自然消失", 0, later.total());
    }

    @Test
    public void capacityEvictsLeastRecentlyUsed() {
        RiskFactAggregator aggregator = aggregator(60_000, 2);
        aggregator.onFact(1L, "x", -1, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
        aggregator.onFact(2L, "x", -1, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
        aggregator.onFact(1L, "x", -1, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);
        aggregator.onFact(3L, "x", -1, RiskLevel.L0_NORMAL, RiskSignalResult.ALLOWED);

        assertEquals(2, aggregator.trackedPlayers());
        assertEquals("2 是最久未用的，被淘汰", 0, aggregator.factsOf(2L, System.currentTimeMillis()).total());
    }

    @Test
    public void similarIntervalTolerance() {
        assertTrue(RiskFactAggregator.similar(1000, 1015));
        assertTrue(RiskFactAggregator.similar(1000, 1020));
        assertTrue(!RiskFactAggregator.similar(1000, 1500));
        assertTrue(!RiskFactAggregator.similar(-1, -1));
    }
}
