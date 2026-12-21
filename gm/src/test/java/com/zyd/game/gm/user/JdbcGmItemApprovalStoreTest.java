package com.zyd.game.gm.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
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
 * {@code gm_item_approval} 的真实读写（连 MySQL / MariaDB）。
 *
 * <p><b>为什么必须连真库</b>：这里守的是唯一键与两条读 SQL 的语义 ——
 * {@code Uk_FinalCommand} 对 PENDING 行的多个 NULL 是否放行、第二个最终决定是否被拒，
 * 以及「最新一条」「仍待审批」两个查询在真实数据下的取舍。假库在这几点上给不出生产同款答案。
 *
 * <p><b>开启方式</b>：{@code -Dgm.db.properties=<仓库外的 properties>}（与审计、命令用例同一份）。
 * 缺省时整类跳过。
 *
 * <p><b>为什么清理自己写的行</b>：审批证据在生产上是只增不改的追责记录，但测试留下的
 * {@code PENDING} 行会出现在审批队列里，污染运维视图；用例结束按 {@code CommandId} 删掉自己写的。
 */
class JdbcGmItemApprovalStoreTest {

    private static final String PROPERTY = "gm.db.properties";

    private static HikariDataSource dataSource;

    private static JdbcGmItemApprovalStore store;

    private final String commandId = "test-" + UUID.randomUUID();

    private final String digest = GmItemCommand.digestOf(7L, "GM_GRANT",
            List.of(new GmItemCommand.Row("currency", 1, 500)));

    @BeforeAll
    static void openPool() throws Exception {
        Properties properties = loadProperties();
        dataSource = HikariPools.create(
                properties.getProperty("url"),
                properties.getProperty("user"),
                properties.getProperty("password"),
                properties.getProperty("driver"),
                null,
                "gm-item-approval-test");
        store = new JdbcGmItemApprovalStore(new Jdbc(dataSource));
    }

    @AfterAll
    static void closePool() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    private static Properties loadProperties() throws Exception {
        String path = System.getProperty(PROPERTY);
        Assumptions.assumeTrue(path != null && !path.isBlank(),
                "未指定 -D" + PROPERTY + "，跳过真实库用例（不把「跳过了」当成「通过了」）");
        Properties properties = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            properties.load(in);
        }
        return properties;
    }

    private GmItemApproval pending(long nowMs) {
        return new GmItemApproval(0L, commandId, GmItemApproval.Decision.PENDING, null, null, digest,
                "rule 1", null, null, null, nowMs, null);
    }

    private GmItemApproval finalDecision(GmItemApproval.Decision decision, long nowMs) {
        return new GmItemApproval(0L, commandId, decision, commandId, "bob", digest, "rule 1", null, "ok",
                null, nowMs, nowMs);
    }

    private void cleanup() {
        new Jdbc(dataSource).update("DELETE FROM gm_item_approval WHERE CommandId = ?", commandId);
    }

    @Test
    void pendingRoundTripsAndIsListedInQueue() {
        long now = System.currentTimeMillis();
        try {
            store.insertPending(pending(now));

            GmItemApproval latest = store.findLatest(commandId).orElseThrow();
            assertEquals(GmItemApproval.Decision.PENDING, latest.decision());
            assertEquals(digest, latest.payloadDigest());
            assertEquals("rule 1", latest.ruleSnapshot(), "命中规则快照必须能原样读回（事后重建为何需要审批）");
            assertTrue(latest.decidedAtMs() == null, "PENDING 行没有决定时刻");

            assertTrue(store.findPending(1000).stream()
                            .anyMatch(row -> row.commandId().equals(commandId)),
                    "待审批命令必须出现在队列里");
        } finally {
            cleanup();
        }
    }

    @Test
    void finalDecisionLeavesQueueAndCannotBeDuplicated() {
        long now = System.currentTimeMillis();
        try {
            store.insertPending(pending(now));
            store.insertFinal(finalDecision(GmItemApproval.Decision.APPROVED, now));

            GmItemApproval latest = store.findLatest(commandId).orElseThrow();
            assertEquals(GmItemApproval.Decision.APPROVED, latest.decision());
            assertEquals(commandId, latest.finalCommandId());
            assertEquals("bob", latest.approver());
            assertTrue(store.findPending(1000).stream()
                            .noneMatch(row -> row.commandId().equals(commandId)),
                    "已决定的命令必须离开审批队列");

            // 唯一键：一条命令只能有一个最终决定（并发批准只有一个赢家）。
            assertThrows(RuntimeException.class,
                    () -> store.insertFinal(finalDecision(GmItemApproval.Decision.DENIED, now)),
                    "第二个最终决定必须被唯一键拒绝");
        } finally {
            cleanup();
        }
    }

    @Test
    void multiplePendingRowsAreAllowedButOnlyLatestCounts() {
        long now = System.currentTimeMillis();
        try {
            // Uk_FinalCommand 对 PENDING 行的多个 NULL 必须放行（MySQL 唯一索引允许多个 NULL）。
            store.insertPending(pending(now));
            store.insertPending(pending(now + 1L));

            GmItemApproval latest = store.findLatest(commandId).orElseThrow();
            assertEquals(now + 1L, latest.createdAtMs(), "findLatest 取 ApprovalId 最大的一条");
            Optional<GmItemApproval> pendingRow = store.findPending(1000).stream()
                    .filter(row -> row.commandId().equals(commandId)).findFirst();
            assertTrue(pendingRow.isPresent());
            assertEquals(now + 1L, pendingRow.get().createdAtMs(), "队列里只出现最新一条");
        } finally {
            cleanup();
        }
    }

    @Test
    void batchInsertWritesAllRowsWithSameBatchId() {
        long now = System.currentTimeMillis();
        String second = commandId + "-b";
        try {
            store.insertPending(pending(now));
            store.insertPending(new GmItemApproval(0L, second, GmItemApproval.Decision.PENDING, null, null,
                    digest, "rule 1", null, null, null, now, null));
            String batchId = "B0123456789abcdef-" + now;

            store.insertFinalAll(List.of(
                    withBatch(finalDecision(GmItemApproval.Decision.APPROVED, now), batchId),
                    withBatch(new GmItemApproval(0L, second, GmItemApproval.Decision.APPROVED, second, "bob",
                            digest, "rule 1", null, "ok", null, now, now), batchId)));

            assertEquals(batchId, store.findLatest(commandId).orElseThrow().batchId(),
                    "批量写入的行必须带批次号（真库 VARCHAR 列能存能读）");
            assertEquals(batchId, store.findLatest(second).orElseThrow().batchId());
        } finally {
            cleanup();
            new Jdbc(dataSource).update("DELETE FROM gm_item_approval WHERE CommandId = ?", second);
        }
    }

    @Test
    void batchInsertIsAllOrNothingOnConflict() {
        long now = System.currentTimeMillis();
        String second = commandId + "-b";
        try {
            store.insertPending(pending(now));
            store.insertPending(new GmItemApproval(0L, second, GmItemApproval.Decision.PENDING, null, null,
                    digest, "rule 1", null, null, null, now, null));
            // 第二条已经有一个最终决定：整批必须回滚，第一条不能留下。
            store.insertFinal(new GmItemApproval(0L, second, GmItemApproval.Decision.DENIED, second, "carol",
                    digest, "rule 1", null, "no", null, now, now));

            assertThrows(IllegalStateException.class, () -> store.insertFinalAll(List.of(
                    finalDecision(GmItemApproval.Decision.APPROVED, now),
                    new GmItemApproval(0L, second, GmItemApproval.Decision.APPROVED, second, "bob",
                            digest, "rule 1", null, "ok", null, now, now))));

            assertEquals(GmItemApproval.Decision.PENDING, store.findLatest(commandId).orElseThrow().decision(),
                    "整批回滚：第一条不能留下批准");
        } finally {
            cleanup();
            new Jdbc(dataSource).update("DELETE FROM gm_item_approval WHERE CommandId = ?", second);
        }
    }

    private static GmItemApproval withBatch(GmItemApproval approval, String batchId) {
        return new GmItemApproval(approval.approvalId(), approval.commandId(), approval.decision(),
                approval.finalCommandId(), approval.approver(), approval.payloadDigest(),
                approval.ruleSnapshot(), approval.preview(), approval.reason(), batchId,
                approval.createdAtMs(), approval.decidedAtMs());
    }
}
