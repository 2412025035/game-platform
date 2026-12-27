package com.zyd.game.gm.canary;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.zyd.game.gm.asset.AssetReleaseStore;
import com.zyd.game.gm.risk.GmRiskService;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.server.ResponseStatusException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CanaryDashboardControllerTest {

    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(1_700_000_000_000L), ZoneOffset.UTC);

    @TempDir
    Path tempDir;

    // ---------------------------------------------------------------- 看板汇总

    @Test
    void dashboardAggregatesAllSources() throws Exception {
        AssetReleaseStore store = new AssetReleaseStore(tempDir, "default", CLOCK);
        writeManifest("doudizhu", "default", "b-ddz-1");
        writeManifest("doudizhu", "canary-a", "b-ddz-2");

        LoginMetricsFetcher.LoginMetricsSnapshot loginSnapshot = new LoginMetricsFetcher.LoginMetricsSnapshot(
                true, "",
                List.of(new CanaryDashboardView.LoginGroupStats(1, "canary-a", 10, 1, 0.1, 20, 18, 2, 0, 0.1,
                        Map.of("ZONE_CANARY_HIDDEN", 2L), Map.of())),
                List.of(new CanaryDashboardView.ClientMetricGroup(1, "canary-a", "canary-a", "b-shell-1", 5,
                        Map.of("h5_update_failures", 2L, "h5_update_rollbacks", 1L), Map.of("healthy", 5L),
                        Map.of("doudizhu", "b-ddz-2"))));
        CanaryDashboardService.RiskGroupSource risk = hours -> new GmRiskService.GroupStats(
                Map.of("canary-a", 3L), Map.of("canary-a", 1L), Map.of("canary-a", 1L), Map.of("canary-a", 4L));
        FakeRollbackClient rollback = new FakeRollbackClient(true);
        ServerReleaseMetricsFetcher serverFetcher = hours -> new ServerReleaseMetricsFetcher.ServerReleaseSnapshot(
                true, "", List.of(new CanaryDashboardView.ServerReleaseGroupStats("canary-a", 2, 2, 12,
                100, 3, 200, 1, 0, 0.03, 0.005, 0.02)));
        CanaryDashboardService service = new CanaryDashboardService(
                new CanaryDashboardProperties("", "", tempDir.toString(), 500, "http://prom:9090"),
                risk, store, () -> loginSnapshot, rollback, serverFetcher, CLOCK);
        CanaryDashboardController controller = new CanaryDashboardController(service);

        CanaryDashboardView view = controller.dashboard(24);

        assertEquals(24, view.windowHours());
        assertEquals(1_700_000_000_000L, view.generatedAtMs());
        assertEquals(1, view.loginGroups().size());
        assertEquals("canary-a", view.loginGroups().get(0).canaryGroup());
        assertEquals(2L, view.loginGroups().get(0).rejectedReasons().get("ZONE_CANARY_HIDDEN"));
        assertEquals(1, view.clientMetrics().size());
        assertEquals(5L, view.clientMetrics().get(0).reports());
        assertEquals(2L, view.clientMetrics().get(0).counters().get("h5_update_failures"));
        assertEquals(1L, view.clientMetrics().get(0).counters().get("h5_update_rollbacks"));
        assertTrue(view.riskGroups().enabled());
        assertEquals(3L, view.riskGroups().deniesByGroup().get("canary-a"));
        assertEquals(1L, view.riskGroups().appealsByGroup().get("canary-a"));
        assertTrue(view.assetMatrix().enabled());
        assertEquals("default", view.assetMatrix().defaultGroup());
        assertEquals("b-ddz-1", view.assetMatrix().apps().get("doudizhu").get("default").buildId());
        assertEquals("b-ddz-2", view.assetMatrix().apps().get("doudizhu").get("canary-a").buildId());
        assertTrue(view.serverReleaseGroups().enabled());
        assertEquals(1, view.serverReleaseGroups().groups().size());
        assertTrue(view.serverReleaseGroups().error().isEmpty());
        CanaryDashboardView.ServerReleaseGroupStats serverStats = view.serverReleaseGroups().groups().get(0);
        assertEquals("canary-a", serverStats.releaseGroup());
        assertEquals(2L, serverStats.instancesTotal());
        assertEquals(2L, serverStats.instancesUp());
        assertEquals(12L, serverStats.activeSessions());
        assertEquals(100.0, serverStats.inboundFrames(), 1e-9);
        assertEquals(0.03, serverStats.rejectRate(), 1e-9);
        assertEquals(0.005, serverStats.rpcFailureRate(), 1e-9);
        assertFalse(view.serverReleaseGroups().note().isBlank());
        assertEquals(3, view.rollbackActions().size());
        assertTrue(view.rollbackActions().stream().anyMatch(a -> a.dimension().equals("login") && a.executable()));
        assertTrue(view.rollbackActions().stream().anyMatch(a -> a.dimension().equals("asset") && a.executable()));
        assertTrue(view.rollbackActions().stream().anyMatch(a -> a.dimension().equals("server") && !a.executable()));
    }

    @Test
    void dashboardDegradesWhenSourcesUnavailable() {
        CanaryDashboardService service = new CanaryDashboardService(
                new CanaryDashboardProperties("", "", "", 500, ""),
                null, null,
                () -> {
                    throw new IllegalStateException("loginserver down");
                },
                new FakeRollbackClient(false), null, CLOCK);
        CanaryDashboardController controller = new CanaryDashboardController(service);

        CanaryDashboardView view = controller.dashboard(24);

        assertTrue(view.loginGroups().isEmpty());
        assertTrue(view.clientMetrics().isEmpty());
        assertFalse(view.loginMetricsError().isBlank());
        assertFalse(view.riskGroups().enabled());
        assertFalse(view.riskGroups().error().isBlank());
        assertTrue(view.riskGroups().deniesByGroup().isEmpty());
        assertFalse(view.assetMatrix().enabled());
        assertFalse(view.assetMatrix().error().isBlank());
        assertTrue(view.assetMatrix().apps().isEmpty());
        assertFalse(view.serverReleaseGroups().enabled());
        assertTrue(view.serverReleaseGroups().groups().isEmpty());
        assertFalse(view.serverReleaseGroups().error().isBlank());
        assertFalse(view.rollbackActions().isEmpty());
        assertTrue(view.rollbackActions().stream().noneMatch(CanaryDashboardView.RollbackActionView::executable));
    }

    @Test
    void dashboardDegradesWhenServerMetricsFetcherThrows() {
        ServerReleaseMetricsFetcher throwing = hours -> {
            throw new IllegalStateException("prometheus timeout");
        };
        CanaryDashboardService service = new CanaryDashboardService(
                new CanaryDashboardProperties("", "", "", 500, "http://prom:9090"), null, null,
                () -> LoginMetricsFetcher.LoginMetricsSnapshot.empty(""), new FakeRollbackClient(false),
                throwing, CLOCK);
        CanaryDashboardView view = new CanaryDashboardController(service).dashboard(24);

        assertFalse(view.serverReleaseGroups().enabled());
        assertTrue(view.serverReleaseGroups().groups().isEmpty());
        assertTrue(view.serverReleaseGroups().error().contains("IllegalStateException"));
        assertEquals(3, view.rollbackActions().size());
    }

    @Test
    void httpFetcherParsesLoginMetricsJsonAndFailsGracefully() {
        String json = "{\"generatedAtMs\":123,\"environments\":[{\"envId\":2,\"snapshot\":{"
                + "\"loginGroups\":[{\"canaryGroup\":\"canary-a\",\"zoneListTotal\":4,\"zoneListFailed\":1,"
                + "\"chooseTotal\":6,\"chooseOk\":5,\"chooseRejected\":1,\"chooseFailed\":0,"
                + "\"zoneListFailureRate\":0.25,\"chooseFailureRate\":0.1666,"
                + "\"rejectedReasons\":{\"ZONE_CANARY_HIDDEN\":1},\"failedReasons\":{}}],"
                + "\"clientMetrics\":[{\"canaryGroup\":\"canary-a\",\"assetGroup\":\"canary-a\","
                + "\"shellBuildId\":\"b-shell-1\",\"reports\":5,\"counters\":{\"h5_update_failures\":2},"
                + "\"scenarios\":{\"healthy\":5},\"appBuildIds\":{\"doudizhu\":\"b-ddz-2\"}}]}}]}";
        LoginMetricsFetcher.LoginMetricsSnapshot snapshot = HttpLoginMetricsFetcher.parse(json);
        assertTrue(snapshot.available());
        assertEquals(1, snapshot.loginGroups().size());
        CanaryDashboardView.LoginGroupStats login = snapshot.loginGroups().get(0);
        assertEquals(2, login.envId());
        assertEquals("canary-a", login.canaryGroup());
        assertEquals(4L, login.zoneListTotal());
        assertEquals(1L, login.rejectedReasons().get("ZONE_CANARY_HIDDEN"));
        assertEquals(1, snapshot.clientMetrics().size());
        assertEquals(5L, snapshot.clientMetrics().get(0).reports());
        assertEquals("b-ddz-2", snapshot.clientMetrics().get(0).appBuildIds().get("doudizhu"));

        assertFalse(HttpLoginMetricsFetcher.parse("not-json").available());
        LoginMetricsFetcher.LoginMetricsSnapshot empty = HttpLoginMetricsFetcher.parse("{}");
        assertTrue(empty.available());
        assertTrue(empty.loginGroups().isEmpty());
        assertTrue(empty.clientMetrics().isEmpty());
        HttpLoginMetricsFetcher unconfigured = new HttpLoginMetricsFetcher("", 500);
        assertFalse(unconfigured.fetch().available());
        assertTrue(unconfigured.fetch().error().contains("未配置"));
    }

    // ---------------------------------------------------------------- 回滚与审计

    @Test
    void rollbackAssetPromotesAndWritesJournalAudit() throws Exception {
        AssetReleaseStore store = new AssetReleaseStore(tempDir, "default", CLOCK);
        writeManifest("doudizhu", "default", "b-ddz-1");
        writeManifest("doudizhu", "canary-a", "b-ddz-2");
        CanaryDashboardService service = new CanaryDashboardService(
                new CanaryDashboardProperties("", "", "", 500, ""), null, store,
                () -> LoginMetricsFetcher.LoginMetricsSnapshot.empty(""), new FakeRollbackClient(false), null, CLOCK);
        CanaryDashboardController controller = new CanaryDashboardController(service);

        assertThrows(ResponseStatusException.class,
                () -> controller.rollbackAsset(new CanaryDashboardController.RollbackAssetRequest(
                        "doudizhu", "default", "canary-a", true, "回滚"), null));
        assertThrows(ResponseStatusException.class,
                () -> controller.rollbackAsset(null, operator()));

        AssetReleaseStore.ReleaseResult result = controller.rollbackAsset(
                new CanaryDashboardController.RollbackAssetRequest("doudizhu", "default", "canary-a", true,
                        "看板回滚"), operator());
        assertTrue(result.ok());
        assertEquals("ops", result.entry().operator());
        assertEquals("doudizhu", result.entry().appId());
        assertEquals("default", result.entry().fromGroup());
        assertEquals("canary-a", result.entry().toGroup());
        assertEquals("b-ddz-1", result.entry().buildId());
        assertEquals("看板回滚", result.entry().reason());
        // 发布流水（AssetReleaseStore journal）里有审计行
        List<AssetReleaseStore.JournalEntry> journal = store.recentJournal(10);
        assertEquals(1, journal.size());
        assertEquals("ops", journal.get(0).operator());

        // 资源发布未启用：明确 503 而不是静默成功
        CanaryDashboardService disabled = new CanaryDashboardService(
                new CanaryDashboardProperties("", "", tempDir.toString(), 500, ""), null, null,
                () -> LoginMetricsFetcher.LoginMetricsSnapshot.empty(""), new FakeRollbackClient(false), null, CLOCK);
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> new CanaryDashboardController(disabled).rollbackAsset(
                        new CanaryDashboardController.RollbackAssetRequest("doudizhu", "default", "canary-a",
                                true, "回滚"), operator()));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, error.getStatusCode());
    }

    @Test
    void rollbackLoginWritesAuditBeforeAndAfterCallingLoginServer() throws Exception {
        FakeRollbackClient client = new FakeRollbackClient(true);
        CanaryDashboardService service = new CanaryDashboardService(
                new CanaryDashboardProperties("", "", tempDir.toString(), 500, ""), null, null,
                () -> LoginMetricsFetcher.LoginMetricsSnapshot.empty(""), client, null, CLOCK);
        CanaryDashboardController controller = new CanaryDashboardController(service);

        CanaryDashboardService.LoginRollbackResult result = controller.rollbackLogin(
                new CanaryDashboardController.RollbackLoginRequest(1, "紧急回滚"), operator());
        assertTrue(result.ok());
        assertEquals(1, client.calls.size());
        assertEquals(1, client.calls.get(0).envId);
        assertEquals("ops", client.calls.get(0).operator);
        assertEquals("紧急回滚", client.calls.get(0).reason);

        CanaryRollbackJournal journal = new CanaryRollbackJournal(tempDir);
        List<CanaryRollbackJournal.Entry> entries = journal.recent(10);
        assertEquals(2, entries.size());
        // 新的在前：第一条是成功结果，第二条是执行前先落的「已受理」审计
        assertTrue(entries.get(0).ok());
        assertEquals("ok", entries.get(0).result());
        assertEquals("REQUESTED", entries.get(1).result());
        assertTrue(entries.stream().allMatch(e -> e.operator().equals("ops")
                && e.dimension().equals("login") && e.reason().equals("紧急回滚")));
    }

    @Test
    void rollbackLoginFailuresAreAuditedAndRejectedWithoutJournal() throws Exception {
        // 回滚地址未配置：不调用、写 NOT_CONFIGURED 审计、返回 503
        FakeRollbackClient unconfigured = new FakeRollbackClient(false);
        CanaryDashboardService noUrl = new CanaryDashboardService(
                new CanaryDashboardProperties("", "", tempDir.toString(), 500, ""), null, null,
                () -> LoginMetricsFetcher.LoginMetricsSnapshot.empty(""), unconfigured, null, CLOCK);
        ResponseStatusException notConfigured = assertThrows(ResponseStatusException.class,
                () -> new CanaryDashboardController(noUrl).rollbackLogin(
                        new CanaryDashboardController.RollbackLoginRequest(null, "回滚"), operator()));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, notConfigured.getStatusCode());
        assertTrue(unconfigured.calls.isEmpty());
        CanaryRollbackJournal journal = new CanaryRollbackJournal(tempDir);
        assertEquals("NOT_CONFIGURED", journal.recent(1).get(0).result());

        // 登录侧调用失败：写失败审计并返回 502
        FakeRollbackClient failing = new FakeRollbackClient(true);
        failing.fail = true;
        CanaryDashboardService failingService = new CanaryDashboardService(
                new CanaryDashboardProperties("", "", tempDir.toString(), 500, ""), null, null,
                () -> LoginMetricsFetcher.LoginMetricsSnapshot.empty(""), failing, null, CLOCK);
        ResponseStatusException failed = assertThrows(ResponseStatusException.class,
                () -> new CanaryDashboardController(failingService).rollbackLogin(
                        new CanaryDashboardController.RollbackLoginRequest(null, "回滚失败用例"), operator()));
        assertEquals(HttpStatus.BAD_GATEWAY, failed.getStatusCode());
        List<CanaryRollbackJournal.Entry> entries = journal.recent(1);
        assertFalse(entries.get(0).ok());
        assertTrue(entries.get(0).result().startsWith("FAILED:"));

        // 没有可写审计目录：直接拒绝，不执行切换
        FakeRollbackClient shouldNotRun = new FakeRollbackClient(true);
        CanaryDashboardService noJournal = new CanaryDashboardService(
                new CanaryDashboardProperties("", "", "", 500, ""), null, null,
                () -> LoginMetricsFetcher.LoginMetricsSnapshot.empty(""), shouldNotRun, null, CLOCK);
        ResponseStatusException noRoot = assertThrows(ResponseStatusException.class,
                () -> new CanaryDashboardController(noJournal).rollbackLogin(
                        new CanaryDashboardController.RollbackLoginRequest(null, "回滚"), operator()));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, noRoot.getStatusCode());
        assertTrue(shouldNotRun.calls.isEmpty());

        // 缺少原因：400
        ResponseStatusException missingReason = assertThrows(ResponseStatusException.class,
                () -> new CanaryDashboardController(noUrl).rollbackLogin(
                        new CanaryDashboardController.RollbackLoginRequest(null, " "), operator()));
        assertEquals(HttpStatus.BAD_REQUEST, missingReason.getStatusCode());
    }

    // ---------------------------------------------------------------- 辅助

    private void writeManifest(String appId, String group, String buildId) throws IOException {
        Path manifest = tempDir.resolve("apps").resolve(appId).resolve("g").resolve(group).resolve("manifest.json");
        Files.createDirectories(manifest.getParent());
        String json = "{\"buildId\":\"" + buildId + "\",\"group\":\"" + group + "\","
                + "\"generatedAtMs\":1700000000000,"
                + "\"files\":[{\"path\":\"entry.js\",\"size\":10,\"integrity\":\"sha384-abc\"}]}";
        Files.writeString(manifest, json, StandardCharsets.UTF_8);
    }

    private static Authentication operator() {
        return new UsernamePasswordAuthenticationToken("ops", "n/a",
                List.of(new SimpleGrantedAuthority("ROLE_GM_OPERATOR")));
    }

    private static final class FakeRollbackClient implements LoginRollbackClient {
        private final boolean configured;
        private final List<Call> calls = new ArrayList<>();
        private boolean fail;

        private FakeRollbackClient(boolean configured) {
            this.configured = configured;
        }

        @Override
        public boolean configured() {
            return configured;
        }

        @Override
        public void disableCanary(Integer envId, String operator, String reason) throws Exception {
            calls.add(new Call(envId, operator, reason));
            if (fail) {
                throw new IOException("simulated failure");
            }
        }
    }

    private record Call(Integer envId, String operator, String reason) {
    }
}
