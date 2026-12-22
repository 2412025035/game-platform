package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/**
 * 决策面的分组透传：自动入队与观察流水都必须带上 {@code snapshotGroup}，
 * 否则看板按组统计会漏掉全部自动处置。
 */
class RiskDecisionServiceGroupTest {

    @Test
    void effectsCarryConfiguredGroupIntoReviewAndActions() {
        CapturingReviews reviews = new CapturingReviews();
        CapturingActions actions = new CapturingActions();
        RiskDecisionService service = new RiskDecisionService(reviews, actions,
                new DecisionCooldown(60_000L, 100), RiskActionHandler.NONE, new RiskGroup("canary-a"));

        RiskDecision decision = new RiskDecision(EntityType.ACCOUNT, "42", RiskLevel.L5,
                List.of("rule_a"), RiskActionType.BAN, "accounts=3");
        service.apply(RiskDecisionPlanner.plan(List.of(decision)), 1_000L);

        assertEquals(1, reviews.rows.size());
        assertEquals("canary-a", reviews.rows.get(0).group().name());
        assertEquals(1, actions.rows.size(), "handler=NONE 时只有入队流水");
        assertEquals("canary-a", actions.rows.get(0).group().name());
    }

    private static final class CapturingReviews implements RiskReviewStore {
        final List<RiskReview> rows = new ArrayList<>();

        @Override
        public RiskReview insert(RiskReview.NewReview review) {
            RiskReview row = new RiskReview(1L, review.entityType(), review.entityId(), review.level(),
                    review.reason(), review.signals(), RiskReview.Status.PENDING, review.source(),
                    review.createdAtMs(), null, null, null, review.group());
            rows.add(row);
            return row;
        }

        @Override public Optional<RiskReview> find(long id) { return rows.stream().filter(r -> r.reviewId() == id).findFirst(); }
        @Override public List<RiskReview> query(RiskReview.Status s, EntityType t, String id, int limit) { return List.of(); }
        @Override public boolean decide(long id, RiskReview.Status s, String by, String decision, long at) { return false; }
        @Override public long countPending() { return 0; }
        @Override public RiskReviewStore.Counts countsSince(long since) { return new RiskReviewStore.Counts(0, 0, 0, Map.of()); }
        @Override public RiskReviewStore.Breakdown breakdownSince(long since) { return RiskReviewStore.Breakdown.EMPTY; }
    }

    private static final class CapturingActions implements RiskActionStore {
        final List<RiskActionRecord> rows = new ArrayList<>();

        @Override
        public RiskActionRecord append(RiskActionRecord.NewAction action) {
            RiskActionRecord row = new RiskActionRecord(rows.size() + 1L, action.entityType(),
                    action.entityId(), action.action(), action.reason(), action.evidence(),
                    action.operator(), action.expireAtMs(), action.createdAtMs(), action.group());
            rows.add(row);
            return row;
        }

        @Override public List<RiskActionRecord> findByEntity(EntityType t, String id, int limit) { return List.of(); }
        @Override public List<RiskActionRecord> recent(int limit) { return List.of(); }
        @Override public Map<String, Long> countsByActionSince(long since) { return Map.of(); }
    }
}
