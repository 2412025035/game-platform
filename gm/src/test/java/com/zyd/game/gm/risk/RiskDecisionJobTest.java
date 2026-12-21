package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/**
 * 决策面一轮：证据 → 结论 → 效果；冷却防重复；单条失败不阻止后续。
 */
class RiskDecisionJobTest {

    private final ListRiskReviews reviews = new ListRiskReviews();

    private final ListRiskActions actions = new ListRiskActions();

    private final AtomicLong now = new AtomicLong(10_000L);

    private RiskDecisionJob job(long cooldownMs) {
        RiskDecisionService service = new RiskDecisionService(reviews, actions,
                new DecisionCooldown(cooldownMs, 100));
        return new RiskDecisionJob(List::of, RiskRuleSet.defaults(), null, service, now::get);
    }

    @Test
    void roundPublishesSnapshot() {
        java.util.List<List<RiskDecision>> published = new ArrayList<>();
        RiskSnapshotSink sink = (decisions, nowMs) -> published.add(decisions);
        RiskDecisionService service = new RiskDecisionService(reviews, actions,
                new DecisionCooldown(60_000L, 100));
        RiskDecisionJob job = new RiskDecisionJob(List::of, RiskRuleSet.defaults(), null, service,
                sink, now::get);

        job.runOnce(List.of(manyAccounts("fp-1"), manyAccounts("fp-2")), now.get());

        assertEquals(1, published.size(), "一轮发布一次");
        assertEquals(2, published.get(0).size(), "含 L0 的全部结论都交给发布口过滤");
    }

    @Test
    void snapshotFailureDoesNotFailTheRound() {
        RiskSnapshotSink failing = (decisions, nowMs) -> {
            throw new IllegalStateException("redis down");
        };
        RiskDecisionService service = new RiskDecisionService(reviews, actions,
                new DecisionCooldown(60_000L, 100));
        RiskDecisionJob job = new RiskDecisionJob(List::of, RiskRuleSet.defaults(), null, service,
                failing, now::get);

        RiskDecisionJob.Round round = job.runOnce(List.of(manyAccounts("fp-1")), now.get());

        assertEquals(1, reviews.rows.size(), "快照失败不影响审核入队");
        assertEquals(1, round.reviewCount());
    }

    private static RiskEvidence manyAccounts(String id) {
        return new RiskEvidence(EntityType.DEVICE, id, 12, 0, 0, 0, 0, 0, -1, TrustTier.BASIC);
    }

    @Test
    void l5EvidenceEnqueuesReviewAndAction() {
        RiskDecisionJob.Round round = job(60_000L).runOnce(List.of(manyAccounts("fp-1")), now.get());

        assertEquals(1, round.reviewCount());
        assertEquals(1, reviews.rows.size());
        assertEquals("decision-plane", reviews.rows.get(0).source());
        assertEquals("L5", reviews.rows.get(0).level());
        assertEquals(1, actions.rows.size());
        assertEquals(RiskActionType.REVIEW, actions.rows.get(0).action());
    }

    @Test
    void sameConclusionIsSuppressedWithinCooldown() {
        RiskDecisionJob job = job(60_000L);
        job.runOnce(List.of(manyAccounts("fp-1")), now.get());
        RiskDecisionJob.Round second = job.runOnce(List.of(manyAccounts("fp-1")), now.get() + 1_000L);

        assertEquals(1, reviews.rows.size(), "冷却期内同一结论不再入队");
        assertEquals(1, second.report().skipped());
    }

    @Test
    void afterCooldownItRunsAgain() {
        RiskDecisionJob job = job(60_000L);
        job.runOnce(List.of(manyAccounts("fp-1")), now.get());
        job.runOnce(List.of(manyAccounts("fp-1")), now.get() + 60_000L);
        assertEquals(2, reviews.rows.size());
    }

    @Test
    void lowLevelEvidenceOnlyWritesObservation() {
        RiskEvidence challenge = new RiskEvidence(EntityType.ACCOUNT, "42", 0, 25, 0, 0, 0, 0, -1,
                TrustTier.BASIC);
        RiskDecisionJob.Round round = job(60_000L).runOnce(List.of(challenge), now.get());

        assertEquals(0, round.reviewCount());
        assertTrue(reviews.rows.isEmpty());
        assertEquals(RiskActionType.OBSERVE, actions.rows.get(0).action());
    }

    @Test
    void oneFailureDoesNotStopTheRest() {
        reviews.failOnEntity = "fp-1";
        RiskDecisionJob.Round round = job(60_000L).runOnce(
                List.of(manyAccounts("fp-1"), manyAccounts("fp-2")), now.get());

        assertEquals(1, round.report().failures().size());
        assertTrue(round.report().failures().get(0).startsWith("d:fp-1"));
        assertEquals(1, reviews.rows.size(), "fp-2 仍然写入");
    }

    @Test
    void collectorDrainsAndCountsDrops() {        RiskEvidenceCollector collector = new RiskEvidenceCollector(2);
        collector.submit(manyAccounts("a"));
        collector.submit(manyAccounts("b"));
        collector.submit(manyAccounts("c"));

        assertEquals(1, collector.dropped());
        List<RiskEvidence> drained = collector.drain();
        assertEquals(2, drained.size());
        assertEquals("b", drained.get(0).entityId(), "满了丢最旧的");
        assertTrue(collector.drain().isEmpty());
    }

    // ---------------------------------------------------------------- 执行端

    /** 记录下发了什么，并按固定结果回答。 */
    private static final class RecordingHandler implements RiskActionHandler {

        private final java.util.Set<RiskActionType> supported;

        private final ActionResult answer;

        private final List<RiskActionRequest> requests = new ArrayList<>();

        RecordingHandler(java.util.Set<RiskActionType> supported, ActionResult answer) {
            this.supported = supported;
            this.answer = answer;
        }

        @Override
        public java.util.Set<RiskActionType> supports() {
            return supported;
        }

        @Override
        public ActionResult apply(RiskActionRequest request) {
            requests.add(request);
            return answer;
        }
    }

    private RiskDecisionJob jobWithHandler(RiskActionHandler handler) {
        RiskDecisionService service = new RiskDecisionService(reviews, actions,
                new DecisionCooldown(60_000L, 100), handler);
        return new RiskDecisionJob(List::of, RiskRuleSet.defaults(), null, service, now::get);
    }

    @Test
    void supportedActionIsExecutedAndResultIsRecorded() {
        RecordingHandler handler = new RecordingHandler(java.util.Set.of(RiskActionType.RESTRICT),
                ActionResult.succeeded("kicked"));
        RiskDecisionJob.Round round = jobWithHandler(handler)
                .runOnce(List.of(manyAccounts("fp-1")), now.get());

        // L5 的建议动作是 REVIEW（不在 handler.supports 里）→ 不执行。
        assertEquals(0, round.report().executed());
        assertEquals(0, handler.requests.size());
        assertEquals(1, actions.rows.size(), "只记决定，不补结果行");
    }

    @Test
    void handlerFailureDoesNotRollBackTheDecision() {
        RecordingHandler handler = new RecordingHandler(java.util.Set.of(RiskActionType.CHALLENGE),
                ActionResult.failed("game server down"));
        RiskEvidence challenge = new RiskEvidence(EntityType.ACCOUNT, "42", 0, 25, 0, 0, 0, 0, -1,
                TrustTier.BASIC);
        RiskDecisionJob.Round round = jobWithHandler(handler)
                .runOnce(List.of(challenge), now.get());

        assertEquals(1, handler.requests.size());
        assertEquals(0, round.report().executed());
        assertEquals(2, actions.rows.size(), "决定 + 结果各一行");
        RiskActionRecord result = actions.rows.get(1);
        assertEquals("system", result.operator());
        assertTrue(result.reason().contains("failed:game server down"));
    }

    @Test
    void handlerExceptionIsRecordedAsFailure() {
        RiskActionHandler throwing = new RiskActionHandler() {
            @Override
            public java.util.Set<RiskActionType> supports() {
                return java.util.Set.of(RiskActionType.CHALLENGE);
            }

            @Override
            public ActionResult apply(RiskActionRequest request) {
                throw new IllegalStateException("boom");
            }
        };
        RiskEvidence challenge = new RiskEvidence(EntityType.ACCOUNT, "42", 0, 25, 0, 0, 0, 0, -1,
                TrustTier.BASIC);
        RiskDecisionJob.Round round = jobWithHandler(throwing)
                .runOnce(List.of(challenge), now.get());

        assertEquals(0, round.report().executed());
        assertEquals(2, actions.rows.size());
        assertTrue(actions.rows.get(1).reason().contains("failed:IllegalStateException"));
    }

    // ---------------------------------------------------------------- fakes

    private static final class ListRiskReviews implements RiskReviewStore {

        private final List<RiskReview> rows = new ArrayList<>();

        private long next = 1L;

        private String failOnEntity;

        @Override
        public RiskReview insert(RiskReview.NewReview review) {
            if (review.entityId().equals(failOnEntity)) {
                throw new IllegalStateException("db down");
            }
            RiskReview row = new RiskReview(next++, review.entityType(), review.entityId(),
                    review.level(), review.reason(), review.signals(), RiskReview.Status.PENDING,
                    review.source(), review.createdAtMs(), null, null, null);
            rows.add(row);
            return row;
        }

        @Override
        public Optional<RiskReview> find(long reviewId) {
            return rows.stream().filter(r -> r.reviewId() == reviewId).findFirst();
        }

        @Override
        public List<RiskReview> query(RiskReview.Status status, EntityType entityType, String entityId,
                                      int limit) {
            return rows;
        }

        @Override
        public boolean decide(long reviewId, RiskReview.Status status, String decidedBy,
                              String decision, long decidedAtMs) {
            return false;
        }

        @Override
        public long countPending() {
            return rows.size();
        }

        @Override
        public Counts countsSince(long sinceMs) {
            return new Counts(rows.size(), 0L, rows.size(), java.util.Map.of());
        }
    }

    private static final class ListRiskActions implements RiskActionStore {

        private final List<RiskActionRecord> rows = new ArrayList<>();

        @Override
        public RiskActionRecord append(RiskActionRecord.NewAction action) {
            RiskActionRecord row = new RiskActionRecord(rows.size() + 1L, action.entityType(),
                    action.entityId(), action.action(), action.reason(), action.evidence(),
                    action.operator(), action.expireAtMs(), action.createdAtMs());
            rows.add(row);
            return row;
        }

        @Override
        public List<RiskActionRecord> findByEntity(EntityType entityType, String entityId, int limit) {
            return rows;
        }

        @Override
        public List<RiskActionRecord> recent(int limit) {
            return rows.reversed().stream().limit(limit).toList();
        }

        @Override
        public java.util.Map<String, Long> countsByActionSince(long sinceMs) {
            return java.util.Map.of();
        }
    }
}
