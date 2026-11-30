package com.zyd.game.misc.item.reconcile;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.zyd.game.misc.item.reconcile.ItemReconciler.Report;
import com.zyd.game.misc.item.reconcile.ReconcileRecords.GmCommand;
import com.zyd.game.misc.item.reconcile.ReconcileRecords.LedgerSummary;
import com.zyd.game.misc.item.reconcile.ReconcileRecords.ServerCommand;

/**
 * {@link ItemReconciler}、{@link ItemReconcileReportWriter} 与 {@link ItemCrashWindowReconcileMain}
 * 的纯内存单元测试：覆盖崩溃窗口缺失、未定案、半落库、载荷冲突、结论矛盾与 CLI 参数校验。
 */
public class ItemReconcilerTest {

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private static final String DIGEST_A = "a".repeat(64);
    private static final String DIGEST_B = "b".repeat(64);

    private static GmCommand gm(String id, long userId, String status, String resultCode) {
        return new GmCommand(id, "ops", userId, "GM_GRANT", "currency:1001:50", DIGEST_A,
                status, resultCode, 1, 1_000L, 2_000L,
                "COMMITTED".equals(status) || "REJECTED".equals(status) ? 2_000L : null);
    }

    @Test
    public void committedAndMatchedIsClean() {
        Report report = ItemReconciler.reconcile(
                List.of(gm("cmd-1", 101L, "COMMITTED", "SUCCESS")),
                Map.of("cmd-1", new ServerCommand("cmd-1", 101L, DIGEST_A, "SUCCESS", 1_500L)),
                Map.of("cmd-1", new LedgerSummary("cmd-1", 1, Set.of(101L), Set.of(DIGEST_A))));

        assertFalse("全部对齐不应报异常", report.hasIssues());
        assertEquals(Integer.valueOf(1), report.counts().get(ReconcileStatus.MATCHED));
        assertEquals(ReconcileStatus.MATCHED, report.entries().get(0).status());
    }

    @Test
    public void committedMissingOnServerFlagsCrashWindow() {
        Report report = ItemReconciler.reconcile(
                List.of(gm("cmd-crash", 102L, "COMMITTED", "SUCCESS")),
                Map.of(),
                Map.of());

        assertTrue("崩溃窗口缺失必须告警", report.hasIssues());
        assertEquals(1, report.attentionCount());
        assertEquals(ReconcileStatus.MISSING_ON_SERVER, report.entries().get(0).status());
        assertTrue("确认命令表未清理后可按原 id 重试",
                report.entries().get(0).status().retrySafeWithSameId());
    }

    @Test
    public void ledgerWithoutCommandForbidsBlindRetry() {
        Report report = ItemReconciler.reconcile(
                List.of(gm("cmd-half", 103L, "COMMITTED", "SUCCESS")),
                Map.of(),
                Map.of("cmd-half", new LedgerSummary("cmd-half", 2, Set.of(103L), Set.of(DIGEST_A))));

        assertTrue(report.hasIssues());
        assertEquals(ReconcileStatus.ANOMALY_LEDGER_WITHOUT_COMMAND, report.entries().get(0).status());
        assertFalse("有流水无命令记录时严禁盲目重试（会绕过判重导致双发）",
                report.entries().get(0).status().retrySafeWithSameId());
    }

    @Test
    public void unknownAlreadyOnServerAndMissingAreSeparated() {
        Report report = ItemReconciler.reconcile(
                List.of(
                        gm("cmd-unk-hit", 201L, "UNKNOWN", null),
                        gm("cmd-unk-miss", 202L, "UNKNOWN", null)),
                Map.of("cmd-unk-hit", new ServerCommand("cmd-unk-hit", 201L, DIGEST_A, "SUCCESS", 1_600L)),
                Map.of());

        assertEquals(2, report.attentionCount());
        assertEquals(ReconcileStatus.PENDING_ALREADY_ON_SERVER, report.entries().get(0).status());
        assertEquals(ReconcileStatus.PENDING_MISSING_ON_SERVER, report.entries().get(1).status());
        assertTrue(report.entries().get(0).status().retrySafeWithSameId());
        assertTrue(report.entries().get(1).status().retrySafeWithSameId());
    }

    @Test
    public void payloadDigestOrUserMismatchIsHighRisk() {
        Report report = ItemReconciler.reconcile(
                List.of(
                        gm("cmd-digest", 301L, "COMMITTED", "SUCCESS"),
                        gm("cmd-user", 302L, "COMMITTED", "SUCCESS")),
                Map.of(
                        "cmd-digest", new ServerCommand("cmd-digest", 301L, DIGEST_B, "SUCCESS", 1_500L),
                        "cmd-user", new ServerCommand("cmd-user", 999L, DIGEST_A, "SUCCESS", 1_500L)),
                Map.of());

        assertEquals(Integer.valueOf(2), report.counts().get(ReconcileStatus.MISMATCH_PAYLOAD_OR_USER));
        assertFalse(report.entries().get(0).status().retrySafeWithSameId());
        assertFalse(report.entries().get(1).status().retrySafeWithSameId());
    }

    @Test
    public void rejectedGmWithSuccessOnServerIsResultMismatch() {
        Report report = ItemReconciler.reconcile(
                List.of(
                        gm("cmd-bad", 401L, "REJECTED", "EXCEED_LIMIT"),
                        gm("cmd-ok-rej", 402L, "REJECTED", "EXCEED_LIMIT"),
                        gm("cmd-cancel", 403L, "CANCELLED", null)),
                Map.of(
                        "cmd-bad", new ServerCommand("cmd-bad", 401L, DIGEST_A, "SUCCESS", 1_500L),
                        "cmd-ok-rej", new ServerCommand("cmd-ok-rej", 402L, DIGEST_A, "EXCEED_LIMIT", 1_500L)),
                Map.of());

        assertEquals(ReconcileStatus.MISMATCH_RESULT, report.entries().get(0).status());
        assertEquals(ReconcileStatus.TERMINAL_NO_GRANT_MATCHED, report.entries().get(1).status());
        assertEquals(ReconcileStatus.TERMINAL_NO_GRANT_MATCHED, report.entries().get(2).status());
        assertEquals(1, report.attentionCount());
    }

    @Test
    public void reportWriterProducesUtf8TsvAndSummary() throws IOException {
        Report report = ItemReconciler.reconcile(
                List.of(
                        gm("cmd-1", 101L, "COMMITTED", "SUCCESS"),
                        gm("cmd-2", 102L, "COMMITTED", "SUCCESS")),
                Map.of("cmd-1", new ServerCommand("cmd-1", 101L, DIGEST_A, "SUCCESS", 1_500L)),
                Map.of());

        Path outDir = temp.newFolder("out").toPath();
        ItemReconcileReportWriter.WrittenFiles files =
                ItemReconcileReportWriter.write(outDir, 1_000L, 5_000L, report);

        String tsv = Files.readString(files.tsvPath(), StandardCharsets.UTF_8);
        String summary = Files.readString(files.summaryPath(), StandardCharsets.UTF_8);
        assertEquals("表头 + 2 条明细", 3, tsv.split("\n").length);
        assertTrue(tsv.contains("cmd-2\tMISSING_ON_SERVER\ttrue\ttrue"));
        assertTrue(summary.contains("MISSING_ON_SERVER: 1"));
        assertTrue(summary.contains("cmd-2"));
    }

    @Test
    public void cliRejectsMissingArgsAndConflictingWindowFlags() throws IOException {
        Clock clock = Clock.fixed(Instant.ofEpochMilli(10_000_000L), ZoneOffset.UTC);
        ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
        ByteArrayOutputStream errBytes = new ByteArrayOutputStream();

        int codeMissing = ItemCrashWindowReconcileMain.run(
                new String[]{"--gm-db=a.properties"},
                clock,
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        assertEquals(2, codeMissing);
        assertTrue(errBytes.toString(StandardCharsets.UTF_8).contains("--item-db"));

        Path badProps = temp.newFile("bad.properties").toPath();
        Files.writeString(badProps,
                "url=jdbc:mysql://127.0.0.1:3306/db\nuser=root\npassword=\ndriver=com.example.NoSuchReconcileDriver\n",
                StandardCharsets.UTF_8);
        errBytes.reset();
        int codeBadDriver = ItemCrashWindowReconcileMain.run(
                new String[]{
                        "--gm-db=" + badProps,
                        "--item-db=" + badProps,
                        "--out=" + temp.newFolder("cli-out").toPath(),
                        "--window-minutes=10"},
                clock,
                new PrintStream(outBytes, true, StandardCharsets.UTF_8),
                new PrintStream(errBytes, true, StandardCharsets.UTF_8));
        assertEquals(2, codeBadDriver);
        assertTrue("驱动加载失败必须指名类名",
                errBytes.toString(StandardCharsets.UTF_8).contains("com.example.NoSuchReconcileDriver"));
    }
}
