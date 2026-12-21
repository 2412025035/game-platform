package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * 规划器与冷却：L0 不产生效果、L5 入队、同批去重、冷却期内不重复。
 */
class RiskDecisionPlannerTest {

    private static RiskDecision decision(RiskLevel level, String id, String... rules) {
        return new RiskDecision(EntityType.ACCOUNT, id, level, List.of(rules),
                RiskDecisionRules.suggestedAction(level), "accounts=1");
    }

    @Test
    void l0ProducesNothing() {
        assertNull(RiskDecisionPlanner.toEffect(decision(RiskLevel.L0, "42")));
        assertTrue(RiskDecisionPlanner.plan(List.of(decision(RiskLevel.L0, "42"))).isEmpty());
    }

    @Test
    void l5PlansReviewAndL4PlansObserve() {
        List<RiskDecisionPlanner.Effect> effects = RiskDecisionPlanner.plan(
                List.of(decision(RiskLevel.L5, "42", "accounts>=10"),
                        decision(RiskLevel.L4, "43", "loginFail>=20")));
        assertEquals(2, effects.size());
        assertEquals(RiskDecisionPlanner.Effect.Kind.ENQUEUE_REVIEW, effects.get(0).kind());
        assertEquals(RiskDecisionPlanner.Effect.Kind.OBSERVE, effects.get(1).kind());
        assertEquals("accounts>=10", effects.get(0).reason());
    }

    @Test
    void sameDecisionIsDedupedWithinBatch() {
        List<RiskDecisionPlanner.Effect> effects = RiskDecisionPlanner.plan(
                List.of(decision(RiskLevel.L5, "42", "accounts>=10"),
                        decision(RiskLevel.L5, "42", "accounts>=10")));
        assertEquals(1, effects.size());
    }

    @Test
    void differentEvidenceIsNotDeduped() {
        List<RiskDecisionPlanner.Effect> effects = RiskDecisionPlanner.plan(
                List.of(decision(RiskLevel.L5, "42", "accounts>=10"),
                        decision(RiskLevel.L5, "42", "periodic>=12")));
        assertEquals(2, effects.size(), "证据命中不同 = 新结论，要重新记录");
    }

    @Test
    void reasonIsTruncatedToColumnWidth() {
        String longRule = "x".repeat(100);
        RiskDecisionPlanner.Effect effect = RiskDecisionPlanner.toEffect(
                decision(RiskLevel.L5, "42", longRule));
        assertEquals(64, effect.reason().length());
    }

    @Test
    void cooldownSuppressesSameKeyUntilElapsed() {
        DecisionCooldown cooldown = new DecisionCooldown(60_000L, 10);
        assertTrue(cooldown.tryAcquire("k", 0L));
        assertFalse(cooldown.tryAcquire("k", 59_999L));
        assertTrue(cooldown.tryAcquire("k", 60_000L));
    }

    @Test
    void cooldownEvictsOldestKeys() {
        DecisionCooldown cooldown = new DecisionCooldown(60_000L, 2);
        cooldown.tryAcquire("a", 0L);
        cooldown.tryAcquire("b", 0L);
        cooldown.tryAcquire("c", 0L);
        assertEquals(2, cooldown.size());
        // a 被淘汰：再次出现时视为首次。
        assertTrue(cooldown.tryAcquire("a", 1L));
    }
}
