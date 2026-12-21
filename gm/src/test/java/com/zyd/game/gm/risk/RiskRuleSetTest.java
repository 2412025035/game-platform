package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.zyd.game.risk.RiskPolicy;

/**
 * 规则集：默认规则与现有逻辑一致；额外规则取最大值；同名覆盖；永不 L6。
 */
class RiskRuleSetTest {

    private static RiskEvidence evidence(EntityType type, String id, long accounts, long loginFail,
                                         int repeat, TrustTier trust) {
        return new RiskEvidence(type, id, accounts, loginFail, 0, 0, 100L, repeat, -1, trust);
    }

    /** 固定返回某个档位的规则。 */
    private static RiskRule fixed(String name, RiskLevel level) {
        return new RiskRule() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public RiskLevel evaluate(RiskEvidence e, RiskPolicy policy) {
                return level;
            }
        };
    }

    @Test
    void defaultsMatchTheExistingDecisionRules() {
        RiskEvidence worst = evidence(EntityType.DEVICE, "fp-1", 12, 25, 15, TrustTier.BASIC);
        assertEquals(RiskDecisionRules.defaults().decide(worst).level(),
                RiskRuleSet.defaults().evaluate(worst, null).level());
        assertEquals(List.of("evidence-thresholds"), RiskRuleSet.defaults().evaluate(worst, null).reasons());
    }

    @Test
    void policyThresholdsAreApplied() {
        RiskEvidence twoAccounts = evidence(EntityType.DEVICE, "fp-1", 2, 0, 0, TrustTier.BASIC);
        assertEquals(RiskLevel.L0, RiskRuleSet.defaults().evaluate(twoAccounts, null).level());

        RiskPolicy strict = new RiskPolicy(new RiskPolicy.Thresholds(2, 20, 50, 20, 12, 20),
                null, null);
        assertEquals(RiskLevel.L5, RiskRuleSet.defaults().evaluate(twoAccounts, strict).level());
    }

    @Test
    void highestRuleWinsAndIsNamed() {
        RiskRuleSet set = RiskRuleSet.builder()
                .add(fixed("a", RiskLevel.L1))
                .add(fixed("b", RiskLevel.L4))
                .add(fixed("c", RiskLevel.L2))
                .build();
        RiskRuleSet.Verdict verdict = set.evaluate(RiskEvidence.empty(EntityType.ACCOUNT, "42"), null);
        assertEquals(RiskLevel.L4, verdict.level());
        assertEquals(List.of("a", "b", "c"), verdict.reasons(), "理由按规则顺序收集，不只留最高档");
    }

    @Test
    void l0RulesProduceNoReasons() {
        RiskRuleSet set = RiskRuleSet.builder()
                .add(fixed("silent", RiskLevel.L0))
                .add(fixed("loud", RiskLevel.L3))
                .build();
        assertEquals(List.of("loud"),
                set.evaluate(RiskEvidence.empty(EntityType.ACCOUNT, "42"), null).reasons());
    }

    @Test
    void sameNameOverrides() {
        RiskRuleSet set = RiskRuleSet.builder()
                .add(fixed("dup", RiskLevel.L5))
                .add(fixed("dup", RiskLevel.L1))
                .build();
        assertEquals(List.of("dup"), set.names());
        assertEquals(RiskLevel.L1, set.evaluate(RiskEvidence.empty(EntityType.ACCOUNT, "42"), null).level());
    }

    @Test
    void removeDisablesADefaultRule() {
        RiskRuleSet set = RiskRuleSet.builder()
                .add(new RiskRuleSet.EvidenceThresholdRule())
                .add(new RiskRuleSet.NoAutoBanRule())
                .remove("evidence-thresholds")
                .build();
        assertEquals(List.of("no-auto-ban"), set.names());
    }

    @Test
    void neverProducesBeyondReview() {
        RiskEvidence worst = evidence(EntityType.DEVICE, "fp-1", 1000, 1000, 1000, TrustTier.BASIC);
        RiskRuleSet.Verdict verdict = RiskRuleSet.defaults().evaluate(worst, null);
        assertEquals(RiskLevel.L5, verdict.level());
        assertEquals(RiskActionType.REVIEW, RiskDecisionRules.suggestedAction(verdict.level()));
    }

    @Test
    void emptyRuleSetIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> RiskRuleSet.builder().build());
        assertThrows(IllegalArgumentException.class, () -> RiskRuleSet.builder().add(null));
    }
}
