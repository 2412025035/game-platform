package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 决策规则：证据 → 档位 → 建议动作；以及「规则永不产生 L6」的守卫。
 */
class RiskDecisionRulesTest {

    private final RiskDecisionRules rules = RiskDecisionRules.defaults();

    private static RiskEvidence evidence(EntityType type, String id, long accounts, long loginFail,
                                        long throttled, long gate, int repeat, long minInterval,
                                        TrustTier trust) {
        return new RiskEvidence(type, id, accounts, loginFail, throttled, gate, 100L, repeat,
                minInterval, trust);
    }

    @Test
    void cleanEvidenceGivesL0AndNoAction() {
        RiskDecision decision = rules.decide(RiskEvidence.empty(EntityType.ACCOUNT, "42"));
        assertEquals(RiskLevel.L0, decision.level());
        assertNull(decision.suggestedAction());
        assertFalse(decision.needsReview());
        assertTrue(decision.ruleHits().isEmpty());
    }

    @Test
    void manyAccountsOnOneDeviceGoesToReview() {
        RiskDecision decision = rules.decide(evidence(EntityType.DEVICE, "fp-1", 12, 0, 0, 0, 0, -1,
                TrustTier.BASIC));
        assertEquals(RiskLevel.L5, decision.level());
        assertTrue(decision.needsReview());
        assertEquals(RiskActionType.REVIEW, decision.suggestedAction());
        assertTrue(decision.ruleHits().contains("accounts>=10"));
    }

    @Test
    void periodicBurstGoesToReview() {
        RiskDecision decision = rules.decide(evidence(EntityType.USER, "7", 0, 0, 0, 0, 15, -1,
                TrustTier.BASIC));
        assertEquals(RiskLevel.L5, decision.level());
    }

    @Test
    void loginFailuresGoToChallenge() {
        RiskDecision decision = rules.decide(evidence(EntityType.ACCOUNT, "42", 0, 25, 0, 0, 0, -1,
                TrustTier.BASIC));
        assertEquals(RiskLevel.L4, decision.level());
        assertEquals(RiskActionType.CHALLENGE, decision.suggestedAction());
        assertFalse(decision.needsReview());
    }

    @Test
    void trustedTierLowersOneStepButKeepsEvidence() {
        RiskEvidence basic = evidence(EntityType.ACCOUNT, "42", 0, 25, 0, 0, 0, -1, TrustTier.BASIC);
        RiskEvidence trusted = evidence(EntityType.ACCOUNT, "42", 0, 25, 0, 0, 0, -1, TrustTier.TRUSTED);

        assertEquals(RiskLevel.L4, rules.decide(basic).level());
        assertEquals(RiskLevel.L3, rules.decide(trusted).level());
        assertEquals(rules.decide(basic).ruleHits(), rules.decide(trusted).ruleHits(),
                "降档不改变命中证据");
    }

    @Test
    void trustedStillReviewsExtremeEvidence() {
        RiskDecision decision = rules.decide(evidence(EntityType.DEVICE, "fp-1", 12, 0, 0, 0, 0, -1,
                TrustTier.TRUSTED));
        assertEquals(RiskLevel.L4, decision.level(), "可信只降一档，不会把 L5 变成 L3");
    }

    @Test
    void rulesNeverProduceBan() {
        RiskEvidence worst = evidence(EntityType.DEVICE, "fp-1", 1000, 1000, 1000, 1000, 1000, 0,
                TrustTier.BASIC);
        RiskDecision decision = rules.decide(worst);
        assertEquals(RiskLevel.L5, decision.level());
        assertFalse(decision.needsReview() && decision.suggestedAction() == RiskActionType.BAN);
    }

    @Test
    void thresholdsMustBePositive() {
        assertThrows(IllegalArgumentException.class,
                () -> new RiskDecisionRules.Thresholds(0, 20, 50, 20, 12, 20));
        assertThrows(IllegalArgumentException.class,
                () -> new RiskDecisionRules.Thresholds(10, 20, 50, 20, 12, -1));
    }

    @Test
    void levelCodeIsTwoLetters() {
        RiskDecision decision = rules.decide(evidence(EntityType.ACCOUNT, "42", 0, 25, 0, 0, 0, -1,
                TrustTier.BASIC));
        assertEquals("L4", decision.levelCode());
    }

    @Test
    void summaryHasCountsButNoContent() {
        RiskEvidence item = evidence(EntityType.ACCOUNT, "42", 3, 2, 1, 0, 4, 30, TrustTier.BASIC);
        String summary = item.summary();
        assertTrue(summary.contains("accounts=3"));
        assertTrue(summary.contains("loginFail=2"));
        assertEquals(List.of("accounts=3", "loginFail=2", "throttled=1", "maxRepeat=4"), item.nonZero());
    }
}
