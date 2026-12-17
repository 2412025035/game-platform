package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import com.zyd.game.risk.RiskFacts;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskScore;
import com.zyd.game.risk.RiskScoringRules;

/** 评分规则：阈值 → 分数 → 档位，且本地最高只到 L3。 */
public class RiskScoringRulesTest {

    private static RiskFacts facts(long userId, long total, long throttled, long gateRejected,
                                   int maxRepeat, long minIntervalMs) {
        return new RiskFacts(userId, total, throttled, gateRejected, maxRepeat, minIntervalMs);
    }

    @Test
    public void cleanPlayerScoresZero() {
        RiskScore score = RiskScoringRules.defaults().score(facts(1, 100, 0, 0, 1, 800));
        assertEquals(0, score.score());
        assertEquals(RiskLevel.L0_NORMAL, score.level());
        assertTrue(score.reasons().isEmpty());
    }

    @Test
    public void periodicBotReachesL3() {
        RiskScore score = RiskScoringRules.defaults().score(facts(1, 50, 0, 0, 25, 1000));
        assertEquals("周期连击 >= L3 阈值", RiskLevel.L3_RESTRICT_FEATURE, score.level());
        assertTrue(score.reasons().contains("periodic>=L3"));
    }

    @Test
    public void throttledAndRejectedAccumulate() {
        RiskScore score = RiskScoringRules.defaults().score(facts(1, 50, 25, 15, 1, 500));
        assertTrue("限频 25 + 门禁 15 + 阈值命中", score.score() >= 55);
        assertTrue(score.level().ordinal() >= RiskLevel.L2_THROTTLE.ordinal());
    }

    @Test
    public void localScoringNeverExceedsL3() {
        RiskScore score = RiskScoringRules.defaults().score(facts(1, 999, 999, 999, 999, 1));
        assertTrue("更高档必须来自服务与人工确认", score.level().ordinal() <= RiskLevel.L3_RESTRICT_FEATURE.ordinal());
    }

    @Test
    public void nullFactsAreNoRisk() {
        assertEquals(RiskLevel.L0_NORMAL, RiskScoringRules.defaults().score(null).level());
    }

    @Test
    public void thresholdsValidate() {
        org.junit.Assert.assertThrows(IllegalArgumentException.class,
                () -> new RiskScoringRules.RuleThresholds(10, 5, 20, 1, 1, 1));
    }
}
