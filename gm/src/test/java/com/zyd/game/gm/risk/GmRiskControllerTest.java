package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.web.server.ResponseStatusException;

/**
 * 控制器的边界：身份只取会话、批量先整体校验、异常映射到 400/409/503。
 */
class GmRiskControllerTest {

    private final InMemoryStores stores = new InMemoryStores();

    private final AtomicLong now = new AtomicLong(1_000_000L);

    private final GmRiskProperties properties = new GmRiskProperties(true, "test", "testgame",
            new GmRiskProperties.DenyMirror("", 6379), 24L, 24L, null, "");

    private GmRiskController controller() {
        GmRiskService service = new DefaultGmRiskService(stores.reviews, stores.actions,
                stores.whitelists, stores.denies, stores.appeals, stores.mirror, properties, now::get);
        return new GmRiskController(service, new RecentEntityIndex(100));
    }

    private static UsernamePasswordAuthenticationToken alice() {
        return new UsernamePasswordAuthenticationToken("alice", "n/a",
                AuthorityUtils.createAuthorityList("ROLE_GM_OPERATOR"));
    }

    @Test
    void operatorComesFromSessionNotRequestBody() {
        RiskActionRecord record = controller().act(new GmRiskController.ActionRequest(
                RiskActionType.OBSERVE, EntityType.ACCOUNT, "42", "看着", null, null), alice());
        assertEquals("alice", record.operator());
    }

    @Test
    void anonymousCannotAct() {
        AnonymousAuthenticationToken anonymous = new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> controller().act(new GmRiskController.ActionRequest(
                        RiskActionType.OBSERVE, EntityType.ACCOUNT, "42", "看着", null, null), anonymous));
        assertEquals(HttpStatus.FORBIDDEN, error.getStatusCode());
    }

    @Test
    void batchValidatesEverythingBeforeExecuting() {
        // 一条非法 id（空串）→ 整批拒绝，一行都不写。
        assertThrows(IllegalArgumentException.class, () -> controller().actBatch(
                new GmRiskController.BatchActionRequest(RiskActionType.OBSERVE, EntityType.ACCOUNT,
                        List.of("42", " "), "看着", null), alice()));
        assertEquals(0, stores.actions.rows.size());
        assertEquals(0, stores.denies.rows.size());
    }

    @Test
    void batchDeduplicatesAndAppliesEach() {
        GmRiskService.BatchResult result = controller().actBatch(
                new GmRiskController.BatchActionRequest(RiskActionType.OBSERVE, EntityType.ACCOUNT,
                        List.of("42", "42", "43"), "看着", null), alice());
        assertEquals(2, result.applied().size());
        assertTrue(result.failures().isEmpty());
    }

    @Test
    void batchReportsPartialFailureWithoutRollingBack() {
        stores.mirror.failOnId = "43";
        GmRiskService.BatchResult result = controller().actBatch(
                new GmRiskController.BatchActionRequest(RiskActionType.BAN, EntityType.ACCOUNT,
                        List.of("42", "43"), "作弊", 1L), alice());
        assertEquals(1, result.applied().size(), "42 已成功，不回滚");
        assertEquals(1, result.failures().size());
        assertTrue(result.failures().get(0).startsWith("43："));
    }

    @Test
    void conflictMapsTo409() {
        RiskReview review = stores.reviews.insert(new RiskReview.NewReview(EntityType.ACCOUNT, "42",
                "L4", "rule", null, "manual", now.get()));
        controller().decide(review.reviewId(),
                new GmRiskController.DecideRequest(RiskReview.Status.DISMISSED, null), alice());
        GmRiskConflictException error = assertThrows(GmRiskConflictException.class,
                () -> controller().decide(review.reviewId(),
                        new GmRiskController.DecideRequest(RiskReview.Status.BANNED, null), alice()));
        ResponseEntity<Map<String, String>> response = controller().conflict(error);
        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals("REVIEW_ALREADY_DECIDED", response.getBody().get("reason"));
    }

    @Test
    void mirrorMissingMapsTo503() {
        DefaultGmRiskService withoutMirror = new DefaultGmRiskService(stores.reviews, stores.actions,
                stores.whitelists, stores.denies, stores.appeals, null, properties, now::get);
        GmRiskController controller = new GmRiskController(withoutMirror, new RecentEntityIndex(100));
        GmRiskUnavailableException error = assertThrows(GmRiskUnavailableException.class,
                () -> controller.deny(new GmRiskController.DenyRequest(
                        EntityType.ACCOUNT, "42", "作弊", 1L), alice()));
        ResponseEntity<Map<String, String>> response = controller.unavailable(error);
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertEquals("DENY_MIRROR_NOT_CONFIGURED", response.getBody().get("reason"));
    }

    @Test
    void unknownEntityTypeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> controller().history("x", "42", 10));
    }

    @Test
    void overviewCountsPending() {
        stores.reviews.insert(new RiskReview.NewReview(EntityType.IP, "10.0.0.1", "L3", "r", null, "manual", now.get()));
        assertEquals(1L, controller().overview(5).pendingReviews());
    }

    @Test
    void appealAcceptGoesThroughController() {
        stores.denies.rows.add(new RiskLoginDeny(1L, EntityType.ACCOUNT, "42", "作弊", "alice",
                now.get() + 3_600_000L, now.get(), null));
        RiskAppeal appeal = controller().fileAppeal(new GmRiskController.AppealRequest(
                EntityType.ACCOUNT, "42", 7L, "我没有开挂"), alice());

        RiskAppeal decided = controller().decideAppeal(appeal.appealId(),
                new GmRiskController.AppealDecideRequest(RiskAppeal.Status.ACCEPTED, "误封"), alice());

        assertEquals(RiskAppeal.Status.ACCEPTED, decided.status());
        assertEquals("alice", decided.operator());
        assertTrue(stores.denies.rows.get(0).revokedAtMs() != null, "接受申诉要解除拒绝");
    }

    @Test
    void hintEntitiesFeedsTheDecisionPlaneIndex() {
        RecentEntityIndex index = new RecentEntityIndex(100);
        GmRiskController controller = new GmRiskController(null, index);
        // null 服务可用：提示入口不碰审核服务。
        controller.hintEntities(java.util.List.of(
                new GmRiskController.EntityHint("u", "1001"),
                new GmRiskController.EntityHint("d", "abc"),
                new GmRiskController.EntityHint("u", "1001")));
        assertEquals(2, index.size());
    }

    @Test
    void hintEntitiesRejectsUnknownType() {
        GmRiskController controller = new GmRiskController(null, new RecentEntityIndex(10));
        assertThrows(IllegalArgumentException.class,
                () -> controller.hintEntities(java.util.List.of(
                        new GmRiskController.EntityHint("z", "1"))));
    }

    // ---------------------------------------------------------------- fakes

    /** 把前面用例里的假实现集中在这里，供控制器用例复用。 */
    private static final class InMemoryStores {

        final FakeReviews reviews = new FakeReviews();

        final FakeActions actions = new FakeActions();

        final FakeWhitelists whitelists = new FakeWhitelists();

        final FakeDenies denies = new FakeDenies();

        final FakeAppeals appeals = new FakeAppeals();

        final FakeMirror mirror = new FakeMirror();
    }

    private static final class FakeReviews implements RiskReviewStore {

        private final List<RiskReview> rows = new ArrayList<>();

        private long next = 1L;

        @Override
        public RiskReview insert(RiskReview.NewReview review) {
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
            return rows.stream()
                    .filter(r -> status == null || r.status() == status)
                    .filter(r -> entityType == null || r.entityType() == entityType)
                    .filter(r -> entityId == null || r.entityId().equals(entityId))
                    .limit(limit)
                    .toList();
        }

        @Override
        public boolean decide(long reviewId, RiskReview.Status status, String decidedBy,
                              String decision, long decidedAtMs) {
            for (int i = 0; i < rows.size(); i++) {
                RiskReview r = rows.get(i);
                if (r.reviewId() == reviewId && r.status().pending()) {
                    rows.set(i, new RiskReview(r.reviewId(), r.entityType(), r.entityId(), r.level(),
                            r.reason(), r.signals(), status, r.source(), r.createdAtMs(), decidedAtMs,
                            decidedBy, decision));
                    return true;
                }
            }
            return false;
        }

        @Override
        public long countPending() {
            return rows.stream().filter(r -> r.status().pending()).count();
        }

        @Override
        public Counts countsSince(long sinceMs) {
            return new Counts(rows.size(), 0L, countPending(), java.util.Map.of());
        }
    }

    private static final class FakeActions implements RiskActionStore {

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
            return rows.stream().filter(r -> r.entityType() == entityType
                    && r.entityId().equals(entityId)).limit(limit).toList();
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

    private static final class FakeWhitelists implements RiskWhitelistStore {

        private final List<RiskWhitelistEntry> rows = new ArrayList<>();

        @Override
        public RiskWhitelistEntry insert(EntityType targetType, String targetValue, String environment,
                                         String reason, String operator, long expireAtMs,
                                         long createdAtMs) {
            RiskWhitelistEntry row = new RiskWhitelistEntry(rows.size() + 1L, targetType,
                    targetValue, environment, reason, operator, expireAtMs, createdAtMs, null);
            rows.add(row);
            return row;
        }

        @Override
        public boolean revoke(long whitelistId, long revokedAtMs) {
            for (int i = 0; i < rows.size(); i++) {
                RiskWhitelistEntry row = rows.get(i);
                if (row.whitelistId() == whitelistId && row.revokedAtMs() == null) {
                    rows.set(i, new RiskWhitelistEntry(row.whitelistId(), row.targetType(),
                            row.targetValue(), row.environment(), row.reason(), row.operator(),
                            row.expireAtMs(), row.createdAtMs(), revokedAtMs));
                    return true;
                }
            }
            return false;
        }

        @Override
        public Optional<RiskWhitelistEntry> find(long whitelistId) {
            return rows.stream().filter(r -> r.whitelistId() == whitelistId).findFirst();
        }

        @Override
        public List<RiskWhitelistEntry> findActive(EntityType targetType, String targetValue,
                                                   String environment, long nowMs) {
            return rows.stream().filter(r -> r.targetType() == targetType
                    && r.targetValue().equals(targetValue) && r.environment().equals(environment)
                    && r.activeAt(nowMs)).toList();
        }

        @Override
        public List<RiskWhitelistEntry> list(int limit) {
            return rows.stream().limit(limit).toList();
        }
    }

    private static final class FakeDenies implements RiskLoginDenyStore {

        private final List<RiskLoginDeny> rows = new ArrayList<>();

        @Override
        public RiskLoginDeny insert(EntityType entityType, String entityId, String reason,
                                    String operator, long untilMs, long createdAtMs) {
            RiskLoginDeny row = new RiskLoginDeny(rows.size() + 1L, entityType, entityId, reason,
                    operator, untilMs, createdAtMs, null);
            rows.add(row);
            return row;
        }

        @Override
        public Optional<RiskLoginDeny> find(long denyId) {
            return rows.stream().filter(r -> r.denyId() == denyId).findFirst();
        }

        @Override
        public List<RiskLoginDeny> findActive(EntityType entityType, String entityId, long nowMs) {
            return rows.stream().filter(r -> r.entityType() == entityType
                    && r.entityId().equals(entityId) && r.activeAt(nowMs)).toList();
        }

        @Override
        public int revokeActive(EntityType entityType, String entityId, long revokedAtMs) {
            int revoked = 0;
            for (int i = 0; i < rows.size(); i++) {
                RiskLoginDeny row = rows.get(i);
                if (row.entityType() == entityType && row.entityId().equals(entityId)
                        && row.activeAt(revokedAtMs)) {
                    rows.set(i, new RiskLoginDeny(row.denyId(), row.entityType(), row.entityId(),
                            row.reason(), row.operator(), row.untilMs(), row.createdAtMs(), revokedAtMs));
                    revoked++;
                }
            }
            return revoked;
        }

        @Override
        public List<RiskLoginDeny> list(int limit) {
            return rows.stream().limit(limit).toList();
        }
    }

    private static final class FakeAppeals implements RiskAppealStore {

        private final List<RiskAppeal> rows = new ArrayList<>();

        @Override
        public RiskAppeal insert(RiskAppeal.NewAppeal appeal) {
            RiskAppeal row = new RiskAppeal(rows.size() + 1L, appeal.entityType(), appeal.entityId(),
                    appeal.userId(), appeal.content(), RiskAppeal.Status.PENDING, null, null,
                    appeal.createdAtMs(), null);
            rows.add(row);
            return row;
        }

        @Override
        public Optional<RiskAppeal> find(long appealId) {
            return rows.stream().filter(r -> r.appealId() == appealId).findFirst();
        }

        @Override
        public List<RiskAppeal> query(RiskAppeal.Status status, EntityType entityType, String entityId,
                                      int limit) {
            return rows.stream()
                    .filter(r -> status == null || r.status() == status)
                    .limit(limit)
                    .toList();
        }

        @Override
        public boolean decide(long appealId, RiskAppeal.Status status, String handleResult,
                              String operator, long decidedAtMs) {
            for (int i = 0; i < rows.size(); i++) {
                RiskAppeal r = rows.get(i);
                if (r.appealId() == appealId && r.status().pending()) {
                    rows.set(i, new RiskAppeal(r.appealId(), r.entityType(), r.entityId(), r.userId(),
                            r.content(), status, handleResult, operator, r.createdAtMs(), decidedAtMs));
                    return true;
                }
            }
            return false;
        }

        @Override
        public long countPending() {
            return rows.stream().filter(r -> r.status().pending()).count();
        }

        @Override
        public Counts countsSince(long sinceMs) {
            return new Counts(rows.size(), 0L, countPending(), java.util.Map.of());
        }
    }

    private static final class FakeMirror implements RiskDenyMirror {

        private String failOnId;

        @Override
        public void refresh(EntityType type, String id, List<RiskLoginDeny> entries) {
            if (id.equals(failOnId)) {
                throw new IllegalStateException("redis down");
            }
        }

        @Override
        public String read(EntityType type, String id) {
            return null;
        }
    }
}
