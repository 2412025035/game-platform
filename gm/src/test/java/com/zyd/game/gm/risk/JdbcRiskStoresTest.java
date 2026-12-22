package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.zaxxer.hikari.HikariDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.pool.HikariPools;

/**
 * 风控四张表的真实读写（连 MySQL / MariaDB）。
 *
 * <p><b>为什么必须连真库</b>：这里守的是条件更新的语义 ——
 * 「处理一条线索两次只有一次成功」、「撤销两次只有一次成功」、
 * 「统计按时间窗分组」。假库在这些点上只能验证自己写的 if，不能验证 SQL。
 *
 * <p><b>开启方式</b>：{@code -Dgm.db.properties=<仓库外的 properties>}（与审计、审批用例同一份）。
 * 缺省时整类跳过。
 *
 * <p><b>清理</b>：用例自己写的行按唯一前缀删除，避免污染 GM 页面。
 */
class JdbcRiskStoresTest {

    private static final String PROPERTY = "gm.db.properties";

    private static HikariDataSource dataSource;

    private static Jdbc jdbc;

    /** 本次运行的唯一前缀：每个用例的实体 id 都以它开头，结束时按它清理。 */
    private static final String TAG_PREFIX = "test-" + UUID.randomUUID() + "-";

    private final String tag = TAG_PREFIX + "case";

    private long now = 1_700_000_000_000L;

    @BeforeAll
    static void openPool() throws Exception {
        String path = System.getProperty(PROPERTY);
        Assumptions.assumeTrue(path != null && !path.isBlank(), "未提供 " + PROPERTY + "，跳过真实库用例");
        Properties properties = new Properties();
        try (var in = Files.newInputStream(Path.of(path))) {
            properties.load(in);
        }
        dataSource = HikariPools.create(properties.getProperty("url"), properties.getProperty("user"),
                properties.getProperty("password"), properties.getProperty("driver"), null,
                "gm-risk-stores-test");
        jdbc = new Jdbc(dataSource);
    }

    @AfterAll
    static void closePool() {
        if (dataSource == null) {
            return;
        }
        // 清理本次运行写的行：窗口计数按时间窗统计，残留会污染下一次运行
        // （文档承诺的「按唯一前缀删除」必须真的执行，而不是只写在注释里）。
        String prefix = TAG_PREFIX + "%";
        try {
            for (String table : new String[] { "risk_review", "risk_action", "risk_whitelist",
                    "risk_appeal", "risk_login_deny" }) {
                String column = table.equals("risk_whitelist") ? "TargetValue" : "EntityId";
                jdbc.update("DELETE FROM " + table + " WHERE " + column + " LIKE ?", prefix);
            }
        } finally {
            dataSource.close();
        }
    }

    @Test
    void reviewDecideIsConditional() {
        JdbcRiskReviewStore store = new JdbcRiskReviewStore(jdbc);
        RiskReview review = store.insert(new RiskReview.NewReview(EntityType.ACCOUNT, tag + "-a",
                "L4", "test", null, "manual", now));

        assertTrue(store.decide(review.reviewId(), RiskReview.Status.DISMISSED, "alice", "误报", now + 1));
        assertFalse(store.decide(review.reviewId(), RiskReview.Status.BANNED, "bob", "我也处理", now + 2),
                "第二次处理必须失败");

        RiskReview reloaded = store.find(review.reviewId()).orElseThrow();
        assertEquals(RiskReview.Status.DISMISSED, reloaded.status());
        assertEquals("alice", reloaded.decidedBy());
    }

    @Test
    void reviewCountsSplitByStatusInWindow() {
        JdbcRiskReviewStore store = new JdbcRiskReviewStore(jdbc);
        long base = now + 10_000L;
        RiskReview first = store.insert(new RiskReview.NewReview(EntityType.IP, tag + "-ip",
                "L3", "test", null, "manual", base));
        store.insert(new RiskReview.NewReview(EntityType.IP, tag + "-ip",
                "L3", "test", null, "manual", base + 1));
        store.decide(first.reviewId(), RiskReview.Status.BANNED, "alice", null, base + 2);

        RiskReviewStore.Counts counts = store.countsSince(base);

        assertEquals(2L, counts.queued());
        assertEquals(1L, counts.decided());
        assertEquals(1L, counts.byStatus().get("BANNED"));
        assertTrue(counts.pending() >= 1L);
    }

    @Test
    void reviewBreakdownSplitsByLevelAndSource() {
        JdbcRiskReviewStore store = new JdbcRiskReviewStore(jdbc);
        long base = now + 110_000L;
        store.insert(new RiskReview.NewReview(EntityType.ACCOUNT, tag + "-bd1",
                "L5", "test", null, "decision-plane", base));
        store.insert(new RiskReview.NewReview(EntityType.ACCOUNT, tag + "-bd2",
                "L5", "test", null, "manual", base + 1));
        store.insert(new RiskReview.NewReview(EntityType.ACCOUNT, tag + "-bd3",
                "L4", "test", null, "manual", base + 2));

        RiskReviewStore.Breakdown breakdown = store.breakdownSince(base);

        assertEquals(2L, breakdown.byLevel().get("L5"));
        assertEquals(1L, breakdown.byLevel().get("L4"));
        assertEquals(2L, breakdown.bySource().get("manual"));
        assertEquals(1L, breakdown.bySource().get("decision-plane"));
    }

    @Test
    void actionLedgerGroupsByAction() {
        JdbcRiskActionStore store = new JdbcRiskActionStore(jdbc);
        long base = now + 20_000L;
        store.append(new RiskActionRecord.NewAction(EntityType.DEVICE, tag + "-d", RiskActionType.OBSERVE,
                "看着", null, "alice", null, base));
        store.append(new RiskActionRecord.NewAction(EntityType.DEVICE, tag + "-d", RiskActionType.OBSERVE,
                "再看", null, "alice", null, base + 1));
        store.append(new RiskActionRecord.NewAction(EntityType.DEVICE, tag + "-d", RiskActionType.BAN,
                "封禁", null, "alice", base + 3_600_000L, base + 2));

        assertEquals(2L, store.countsByActionSince(base).get("OBSERVE"));
        assertEquals(1L, store.countsByActionSince(base).get("BAN"));
        assertEquals(3, store.findByEntity(EntityType.DEVICE, tag + "-d", 10).size());
    }

    @Test
    void whitelistRevokeIsConditional() {
        JdbcRiskWhitelistStore store = new JdbcRiskWhitelistStore(jdbc);
        RiskWhitelistEntry entry = store.insert(EntityType.ACCOUNT, tag + "-w", "test", "压测", "alice",
                now + 3_600_000L, now);

        assertEquals(1, store.findActive(EntityType.ACCOUNT, tag + "-w", "test", now).size());
        assertEquals(0, store.findActive(EntityType.ACCOUNT, tag + "-w", "prod", now).size(),
                "环境不同不生效");
        assertTrue(store.revoke(entry.whitelistId(), now + 1));
        assertFalse(store.revoke(entry.whitelistId(), now + 2), "第二次撤销必须失败");
        assertEquals(0, store.findActive(EntityType.ACCOUNT, tag + "-w", "test", now + 2).size());
    }

    @Test
    void denyRevokeOnlyTouchesActiveRows() {
        JdbcRiskLoginDenyStore store = new JdbcRiskLoginDenyStore(jdbc);
        RiskLoginDeny deny = store.insert(EntityType.ACCOUNT, tag + "-x", "作弊", "alice",
                now + 3_600_000L, now);

        assertEquals(1, store.findActive(EntityType.ACCOUNT, tag + "-x", now).size());
        assertEquals(1, store.revokeActive(EntityType.ACCOUNT, tag + "-x", now + 1));
        assertEquals(0, store.revokeActive(EntityType.ACCOUNT, tag + "-x", now + 2));
        assertFalse(store.find(deny.denyId()).orElseThrow().activeAt(now + 2));
    }

    @Test
    void appealDecideIsConditionalAndCountsInWindow() {
        JdbcRiskAppealStore store = new JdbcRiskAppealStore(jdbc);
        long base = now + 30_000L;
        RiskAppeal appeal = store.insert(new RiskAppeal.NewAppeal(EntityType.ACCOUNT, tag + "-ap", 7L,
                "我没有开挂", base));

        assertEquals(7L, store.find(appeal.appealId()).orElseThrow().userId());
        assertTrue(store.find(appeal.appealId()).orElseThrow().status().pending());
        assertTrue(store.decide(appeal.appealId(), RiskAppeal.Status.ACCEPTED, "误封", "alice", base + 1));
        assertFalse(store.decide(appeal.appealId(), RiskAppeal.Status.REJECTED, "我不同意", "bob", base + 2),
                "第二次处理必须失败");

        RiskAppealStore.Counts counts = store.countsSince(base);
        assertEquals(1L, counts.queued());
        assertEquals(1L, counts.decided());
        assertEquals(1L, counts.byStatus().get("ACCEPTED"));
        assertEquals(0L, counts.byStatus().get("REJECTED"));
    }

    @Test
    void groupIsPersistedAndSplitInStats() {
        RiskGroup canary = new RiskGroup("canary-a");
        long base = now + 40_000L;

        JdbcRiskActionStore actions = new JdbcRiskActionStore(jdbc);
        JdbcRiskAppealStore appeals = new JdbcRiskAppealStore(jdbc);
        JdbcRiskLoginDenyStore denies = new JdbcRiskLoginDenyStore(jdbc);
        JdbcRiskReviewStore reviews = new JdbcRiskReviewStore(jdbc);

        RiskActionRecord action = actions.append(new RiskActionRecord.NewAction(EntityType.ACCOUNT,
                tag + "-grp", RiskActionType.DENY_LOGIN, "封禁", null, "alice", null, base, canary));
        RiskAppeal appeal = appeals.insert(new RiskAppeal.NewAppeal(EntityType.ACCOUNT, tag + "-grp",
                7L, "误封", base, canary));
        RiskLoginDeny deny = denies.insert(canary, EntityType.ACCOUNT, tag + "-grp", "封禁", "alice",
                base + 3_600_000L, base);
        RiskReview review = reviews.insert(new RiskReview.NewReview(EntityType.ACCOUNT, tag + "-grp",
                "L5", "test", null, "decision-plane", base, canary));

        assertEquals("canary-a", action.group().name());
        assertEquals("canary-a", appeal.group().name());
        assertEquals("canary-a", deny.group().name());
        assertEquals("canary-a", review.group().name());
        assertEquals(1L, actions.countsByGroupAndActionSince(base).get("canary-a")
                .get("DENY_LOGIN"));
        assertEquals(1L, appeals.countsSince(base).byGroup().get("canary-a")
                .get("PENDING"));
        assertEquals(1L, reviews.breakdownSince(base).byGroup().get("canary-a"));
    }
}
