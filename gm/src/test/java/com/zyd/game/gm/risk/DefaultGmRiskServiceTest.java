package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

/**
 * 服务层的不变量：每个改变都进流水、时限必须有上限、重复处理只有一个赢家、镜像失败不吞掉。
 */
class DefaultGmRiskServiceTest {

    private final FakeReviews reviews = new FakeReviews();

    private final FakeActions actions = new FakeActions();

    private final FakeWhitelists whitelists = new FakeWhitelists();

    private final FakeDenies denies = new FakeDenies();

    private final FakeAppeals appeals = new FakeAppeals();

    private final FakeMirror mirror = new FakeMirror();

    private final AtomicLong now = new AtomicLong(1_000_000L);

    private final GmRiskProperties properties = new GmRiskProperties(true, "test", "testgame",
            new GmRiskProperties.DenyMirror("", 6379), 24L, 24L, null, "");

    private DefaultGmRiskService service() {
        return new DefaultGmRiskService(reviews, actions, whitelists, denies, appeals, mirror,
                properties, now::get);
    }

    @Test
    void decideReviewWritesActionAndRejectsSecondDecider() {
        RiskReview review = reviews.insert(new RiskReview.NewReview(EntityType.ACCOUNT, "42",
                "L4", "device_multi_account", "accounts=12", "decision-plane", now.get()));

        RiskReview decided = service().decideReview("alice", review.reviewId(),
                RiskReview.Status.DISMISSED, "误报");

        assertEquals(RiskReview.Status.DISMISSED, decided.status());
        assertEquals("alice", decided.decidedBy());
        assertEquals(1, actions.rows.size(), "终态本身也要进流水");
        assertThrows(GmRiskConflictException.class, () -> service().decideReview("bob",
                review.reviewId(), RiskReview.Status.BANNED, "我才是对的"));
    }

    @Test
    void enforcedActionRequiresExpiryWithinCap() {
        assertThrows(IllegalArgumentException.class, () -> service().act("alice",
                RiskActionType.BAN, EntityType.ACCOUNT, "42", "作弊", null, null));
        assertThrows(IllegalArgumentException.class, () -> service().act("alice",
                RiskActionType.BAN, EntityType.ACCOUNT, "42", "作弊", null, 100L));
        RiskActionRecord record = service().act("alice", RiskActionType.BAN, EntityType.ACCOUNT,
                "42", "作弊", "rule=bot_sequence", 2L);
        assertTrue(record.expireAtMs() > now.get());
        assertEquals(1, denies.rows.size(), "封禁要落到登录拒绝");
        assertEquals(1, mirror.refreshes, "落库后要刷新镜像");
    }

    @Test
    void evidenceOnlyActionAllowsNoExpiry() {
        RiskActionRecord record = service().act("alice", RiskActionType.OBSERVE,
                EntityType.DEVICE, "fp-1", "先看着", null, null);
        assertEquals(null, record.expireAtMs());
        assertEquals(0, denies.rows.size());
    }

    @Test
    void unbanRevokesDeny() {
        service().act("alice", RiskActionType.BAN, EntityType.ACCOUNT, "42", "作弊", null, 2L);
        int revoked = service().allowLogin("bob", EntityType.ACCOUNT, "42", "申诉通过");
        assertEquals(1, revoked);
        assertFalse(denies.rows.get(0).activeAt(now.get()));
    }

    @Test
    void whitelistRequiresBoundedExpiryAndIsAudited() {
        assertThrows(IllegalArgumentException.class, () -> service().addWhitelist("alice",
                EntityType.ACCOUNT, "42", "压测", 1000L));
        RiskWhitelistEntry entry = service().addWhitelist("alice", EntityType.ACCOUNT, "42",
                "压测", 1L);
        assertEquals("test", entry.environment());
        assertEquals(RiskActionType.WHITELIST_ADD, actions.rows.get(0).action());
        service().revokeWhitelist("alice", entry.whitelistId(), "压测结束");
        assertThrows(GmRiskConflictException.class, () -> service().revokeWhitelist("alice",
                entry.whitelistId(), "再撤一次"));
    }

    @Test
    void mirrorFailureIsReportedNotSwallowed() {
        DefaultGmRiskService withoutMirror = new DefaultGmRiskService(reviews, actions, whitelists,
                denies, appeals, null, properties, now::get);
        GmRiskUnavailableException error = assertThrows(GmRiskUnavailableException.class,
                () -> withoutMirror.denyLogin("alice", EntityType.ACCOUNT, "42", "作弊", 1L));
        assertEquals("DENY_MIRROR_NOT_CONFIGURED", error.reason());
        assertEquals(0, actions.rows.size(), "镜像失败时不应再写处置流水（库里已写拒绝）");
        assertEquals(1, denies.rows.size(), "权威表已经写了");
    }

    @Test
    void operatorIsRequired() {
        assertThrows(IllegalArgumentException.class, () -> service().decideReview(" ",
                1L, RiskReview.Status.DISMISSED, null));
    }

    @Test
    void enqueueValidatesLevelAndWritesReviewAction() {
        assertThrows(IllegalArgumentException.class, () -> service().enqueueReview("alice",
                EntityType.ACCOUNT, "42", "L9", "举报", null));
        RiskReview review = service().enqueueReview("alice", EntityType.ACCOUNT, "42", "l4",
                "玩家举报多开", "reports=3");
        assertEquals("L4", review.level(), "档位统一大写");
        assertEquals("manual", review.source());
        assertEquals(RiskReview.Status.PENDING, review.status());
        assertEquals(RiskActionType.REVIEW, actions.rows.get(0).action());
        assertEquals("alice", actions.rows.get(0).operator());
    }

    @Test
    void statsSplitsByActionAndCountsActiveEntries() {
        service().enqueueReview("alice", EntityType.ACCOUNT, "42", "L4", "举报", null);
        service().act("alice", RiskActionType.OBSERVE, EntityType.ACCOUNT, "42", "看着", null, null);
        service().act("alice", RiskActionType.BAN, EntityType.ACCOUNT, "42", "作弊", null, 2L);
        service().addWhitelist("alice", EntityType.ACCOUNT, "43", "压测", 2L);

        GmRiskService.Stats stats = service().stats(24);

        assertEquals(1L, stats.reviews().queued());
        assertEquals(1L, stats.actionsByType().get("OBSERVE"));
        assertEquals(1L, stats.actionsByType().get("BAN"));
        assertEquals(1L, stats.activeDenies());
        assertEquals(1L, stats.activeWhitelist());
    }

    @Test
    void statsGroupsDeniesAndFalsePositiveAppeals() {
        RiskGroup canaryA = new RiskGroup("canary-a");
        RiskGroup canaryB = new RiskGroup("canary-b");
        // canary-a：1 次封禁（拒绝）+ 1 条成立申诉（误伤）
        service().act("alice", RiskActionType.BAN, EntityType.ACCOUNT, "42", "作弊", null, 2L, canaryA);
        RiskAppeal accepted = service().fileAppeal("alice", EntityType.ACCOUNT, "42", null, "误封", canaryA);
        service().decideAppeal("alice", accepted.appealId(), RiskAppeal.Status.ACCEPTED, "误封成立");
        // canary-b：1 次拒绝登录，无申诉
        service().denyLogin("alice", EntityType.ACCOUNT, "43", "风险", 2L);
        RiskAppeal rejected = service().fileAppeal("alice", EntityType.ACCOUNT, "44", null, "复核", canaryB);
        service().decideAppeal("alice", rejected.appealId(), RiskAppeal.Status.REJECTED, "维持");

        GmRiskService.GroupStats groups = service().stats(24).groups();

        assertEquals(1L, groups.deniesByGroup().get("canary-a"));
        assertEquals(1L, groups.deniesByGroup().get("default"));
        assertEquals(1L, groups.falsePositivesByGroup().get("canary-a"));
        assertEquals(0L, groups.falsePositivesByGroup().getOrDefault("canary-b", 0L));
        assertEquals(1L, groups.appealsByGroup().get("canary-a"));
        assertEquals(1L, groups.appealsByGroup().get("canary-b"));
    }

    @Test
    void statsIncludesRatesAndBreakdown() {
        service().enqueueReview("alice", EntityType.ACCOUNT, "42", "L5", "举报", null);
        service().enqueueReview("alice", EntityType.DEVICE, "abc", "L4", "举报", null);
        long reviewId = service().reviews(null, null, null, 10).get(0).reviewId();
        service().decideReview("alice", reviewId, RiskReview.Status.BANNED, "确认");

        GmRiskService.Stats stats = service().stats(24);

        // 1 条 BANNED、1 条仍待处理：已处理只有 1 条，确认率 1.0、误报率 0。
        assertEquals(2L, stats.reviews().queued());
        assertEquals(1.0, stats.metrics().confirmRate());
        assertEquals(0.0, stats.metrics().falsePositiveRate());
        assertEquals(1L, stats.breakdown().byLevel().get("L5"));
        assertEquals(1L, stats.breakdown().byLevel().get("L4"));
        assertEquals(2L, stats.breakdown().bySource().get("manual"));
    }

    @Test
    void statsAppealAcceptRateComesFromAcceptedAndRejected() {
        RiskAppeal first = service().fileAppeal("alice", EntityType.ACCOUNT, "42", null, "复核");
        RiskAppeal second = service().fileAppeal("alice", EntityType.ACCOUNT, "43", null, "复核");
        service().decideAppeal("alice", first.appealId(), RiskAppeal.Status.ACCEPTED, "误封");
        service().decideAppeal("alice", second.appealId(), RiskAppeal.Status.REJECTED, "维持");

        assertEquals(0.5, service().stats(24).metrics().appealAcceptRate());
    }

    @Test
    void appealAcceptedLiftsDenyAndRejectsSecondDecider() {
        service().act("alice", RiskActionType.BAN, EntityType.ACCOUNT, "42", "作弊", null, 2L);
        RiskAppeal appeal = service().fileAppeal("bob", EntityType.ACCOUNT, "42", 7L, "我没有开挂");

        RiskAppeal decided = service().decideAppeal("alice", appeal.appealId(),
                RiskAppeal.Status.ACCEPTED, "复核后误封");

        assertEquals(RiskAppeal.Status.ACCEPTED, decided.status());
        assertEquals("alice", decided.operator());
        assertTrue(denies.rows.get(0).revokedAtMs() != null, "接受申诉必须真正解除拒绝");
        assertEquals(2, mirror.refreshes, "封禁 1 次 + 解除 1 次镜像刷新");
        assertThrows(GmRiskConflictException.class, () -> service().decideAppeal("carol",
                appeal.appealId(), RiskAppeal.Status.REJECTED, "我不同意"));
    }

    @Test
    void appealRejectedKeepsDeny() {
        service().act("alice", RiskActionType.BAN, EntityType.ACCOUNT, "42", "作弊", null, 2L);
        RiskAppeal appeal = service().fileAppeal("bob", EntityType.ACCOUNT, "42", 7L, "请复核");

        service().decideAppeal("alice", appeal.appealId(), RiskAppeal.Status.REJECTED, "确认作弊");

        assertNull(denies.rows.get(0).revokedAtMs(), "驳回不能解除拒绝");
    }

    @Test
    void appealAcceptWithBrokenMirrorDoesNotSilentlySucceed() {
        FakeMirror broken = new FakeMirror();
        broken.fail = true;
        DefaultGmRiskService svc = new DefaultGmRiskService(reviews, actions, whitelists, denies,
                appeals, broken, properties, now::get);
        RiskAppeal appeal = svc.fileAppeal("bob", EntityType.ACCOUNT, "42", null, "请复核");

        GmRiskUnavailableException error = assertThrows(GmRiskUnavailableException.class,
                () -> svc.decideAppeal("alice", appeal.appealId(), RiskAppeal.Status.ACCEPTED, "放行"));
        assertEquals("APPEAL_ACCEPTED_DENY_NOT_CLEARED", error.reason());
        assertEquals(RiskAppeal.Status.ACCEPTED, appeals.rows.get(0).status(),
                "申诉已记为通过，但调用方被告知拒绝没解掉");
    }

    @Test
    void appealValidationAndContentNotCopiedIntoLedger() {
        assertThrows(IllegalArgumentException.class, () -> service().fileAppeal("alice",
                EntityType.ACCOUNT, "42", null, "  "));
        assertThrows(IllegalArgumentException.class, () -> service().decideAppeal("alice", 1L,
                RiskAppeal.Status.PENDING, "x"));
        RiskAppeal appeal = service().fileAppeal("alice", EntityType.ACCOUNT, "42", null,
                "我的身份证是被盗用的");
        service().decideAppeal("alice", appeal.appealId(), RiskAppeal.Status.REJECTED, "证据不足");
        for (RiskActionRecord row : actions.rows) {
            assertFalse(row.reason().contains("身份证"), "玩家原文不能进处置流水");
            assertFalse(String.valueOf(row.evidence()).contains("身份证"));
        }
    }

    @Test
    void statsIncludesAppeals() {
        service().fileAppeal("alice", EntityType.ACCOUNT, "42", null, "请复核");
        GmRiskService.Stats stats = service().stats(24);
        assertEquals(1L, stats.appeals().queued());
        assertEquals(1L, stats.appeals().pending());
    }

    // ---------------------------------------------------------------- fakes

    private static final class FakeReviews implements RiskReviewStore {

        private final List<RiskReview> rows = new ArrayList<>();

        private long next = 1L;

        @Override
        public RiskReview insert(RiskReview.NewReview review) {
            RiskReview row = new RiskReview(next++, review.entityType(), review.entityId(),
                    review.level(), review.reason(), review.signals(), RiskReview.Status.PENDING,
                    review.source(), review.createdAtMs(), null, null, null, review.group());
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
                            decidedBy, decision, r.group()));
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
            long queued = rows.stream().filter(r -> r.createdAtMs() >= sinceMs).count();
            long decided = rows.stream().filter(r -> r.decidedAtMs() != null && r.decidedAtMs() >= sinceMs)
                    .count();
            java.util.Map<String, Long> byStatus = new java.util.LinkedHashMap<>();
            for (RiskReview.Status status : RiskReview.Status.values()) {
                if (!status.pending()) {
                    byStatus.put(status.name(), rows.stream()
                            .filter(r -> r.status() == status && r.decidedAtMs() != null
                                    && r.decidedAtMs() >= sinceMs).count());
                }
            }
            return new Counts(queued, decided, countPending(), byStatus);
        }

        @Override
        public Breakdown breakdownSince(long sinceMs) {
            java.util.Map<String, Long> byLevel = new java.util.LinkedHashMap<>();
            java.util.Map<String, Long> bySource = new java.util.LinkedHashMap<>();
            java.util.Map<String, Long> byGroup = new java.util.LinkedHashMap<>();
            for (RiskReview row : rows) {
                if (row.createdAtMs() < sinceMs) {
                    continue;
                }
                byLevel.merge(row.level(), 1L, Long::sum);
                bySource.merge(row.source(), 1L, Long::sum);
                byGroup.merge(row.group().name(), 1L, Long::sum);
            }
            return new Breakdown(byLevel, bySource, byGroup);
        }
    }

    private static final class FakeActions implements RiskActionStore {

        private final List<RiskActionRecord> rows = new ArrayList<>();

        @Override
        public RiskActionRecord append(RiskActionRecord.NewAction action) {
            RiskActionRecord row = new RiskActionRecord(rows.size() + 1L, action.entityType(),
                    action.entityId(), action.action(), action.reason(), action.evidence(),
                    action.operator(), action.expireAtMs(), action.createdAtMs(), action.group());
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
            java.util.Map<String, Long> counts = new java.util.LinkedHashMap<>();
            for (RiskActionRecord row : rows) {
                if (row.createdAtMs() >= sinceMs) {
                    counts.merge(row.action().name(), 1L, Long::sum);
                }
            }
            return counts;
        }

        @Override
        public java.util.Map<String, java.util.Map<String, Long>> countsByGroupAndActionSince(long sinceMs) {
            java.util.Map<String, java.util.Map<String, Long>> result = new java.util.LinkedHashMap<>();
            for (RiskActionRecord row : rows) {
                if (row.createdAtMs() >= sinceMs) {
                    result.computeIfAbsent(row.group().name(), k -> new java.util.LinkedHashMap<>())
                            .merge(row.action().name(), 1L, Long::sum);
                }
            }
            return result;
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
                    appeal.createdAtMs(), null, appeal.group());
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
                    .filter(r -> entityType == null || r.entityType() == entityType)
                    .filter(r -> entityId == null || r.entityId().equals(entityId))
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
                            r.content(), status, handleResult, operator, r.createdAtMs(), decidedAtMs,
                            r.group()));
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
            long queued = rows.stream().filter(r -> r.createdAtMs() >= sinceMs).count();
            long decided = rows.stream().filter(r -> r.decidedAtMs() != null && r.decidedAtMs() >= sinceMs)
                    .count();
            java.util.Map<String, Long> byStatus = new java.util.LinkedHashMap<>();
            for (RiskAppeal.Status status : RiskAppeal.Status.values()) {
                if (!status.pending()) {
                    byStatus.put(status.name(), rows.stream()
                            .filter(r -> r.status() == status && r.decidedAtMs() != null
                                    && r.decidedAtMs() >= sinceMs).count());
                }
            }
            java.util.Map<String, java.util.Map<String, Long>> byGroup = new java.util.LinkedHashMap<>();
            for (RiskAppeal row : rows) {
                if (row.createdAtMs() < sinceMs) {
                    continue;
                }
                byGroup.computeIfAbsent(row.group().name(), k -> new java.util.LinkedHashMap<>())
                        .merge(row.status().name(), 1L, Long::sum);
            }
            return new Counts(queued, decided, countPending(), byStatus, byGroup);
        }
    }

    private static final class FakeMirror implements RiskDenyMirror {

        private int refreshes;

        private boolean fail;

        @Override
        public void refresh(EntityType type, String id, List<RiskLoginDeny> entries) {
            if (fail) {
                throw new IllegalStateException("redis down");
            }
            refreshes++;
        }

        @Override
        public String read(EntityType type, String id) {
            return null;
        }
    }
}
