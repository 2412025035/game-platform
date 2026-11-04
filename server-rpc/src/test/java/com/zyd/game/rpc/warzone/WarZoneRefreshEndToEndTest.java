package com.zyd.game.rpc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.sync.Readiness;
import com.zyd.game.misc.warzone.sync.SyncReport;
import com.zyd.game.misc.warzone.sync.WarZoneNodeCache;
import com.zyd.game.misc.warzone.sync.WarZoneSync;
import com.zyd.game.rpc.core.RpcServer;

/**
 * <b>真实 loopback 的刷新链</b>：发布 → gRPC 取「最新」→ 本地缓存 → 就绪判定。
 *
 * <p>为什么值得单独一组（而不是并进查询用例）：这条链要回答的是
 * 「<b>生效时刻到了，节点手上有没有那一期</b>」—— 它失败时的表现不是报错，
 * 而是活动开了却用了上一期的成员，或者干脆开了个空活动。所以这里断言的是
 * 预加载是否真的发生、缺版本时是否明确 NOT_READY、以及<b>连不上时不能被当成没发布</b>。
 */
public class WarZoneRefreshEndToEndTest {

    private static final long DEADLINE_MS = 5_000L;

    private TestWarZoneStore store;
    private RpcServer server;
    private WarZoneQueryClient client;
    private WarZoneNodeCache cache;
    private WarZoneSync sync;

    @Before
    public void startServer() {
        store = new TestWarZoneStore();
        server = RpcServer.start(0, new WarZoneQueryService(store).bind());
        client = WarZoneQueryClient.connect("127.0.0.1", server.port(), DEADLINE_MS);
        cache = new WarZoneNodeCache();
        sync = new WarZoneSync(client.asSource(), cache);
    }

    @After
    public void stopServer() {
        if (client != null) {
            client.close();
        }
        if (server != null) {
            server.close();
        }
    }

    @Test
    public void latestShouldReturnTheFutureVersionThatIsNotYetEffective() {
        publishCurrent();
        long startV2 = WarZoneFixtures.BASIS + 2 * WarZoneFixtures.DAY;
        publishFuture(startV2);

        WarZoneQueryClient.SnapshotReply latest = client.latest(WarZoneFixtures.PURPOSE);
        assertTrue("latest 必须拿到未来版本，实际：" + latest.status() + " / " + latest.message(), latest.ok());
        assertEquals("按时刻查不到的那一期，latest 要能拿到", 2L, latest.snapshot().snapshotVersion());
        assertEquals("提前发布不能让新版本立刻生效", 1L,
                client.snapshotAt(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS + WarZoneFixtures.DAY)
                        .snapshot().snapshotVersion());
    }

    @Test
    public void latestOnUnpublishedPurposeShouldBeNotPublished() {
        WarZoneQueryClient.SnapshotReply latest = client.latest("cross_event");
        assertEquals(WarZoneQueryClient.SnapshotReply.Status.NOT_PUBLISHED, latest.status());
        assertNull(latest.snapshot());
        assertTrue("原因要人可读，实际：" + latest.message(), latest.message().contains("从未发布过"));
    }

    @Test
    public void syncShouldPreloadTheNextPeriodOverTheWire() {
        publishCurrent();
        long startV2 = WarZoneFixtures.BASIS + 2 * WarZoneFixtures.DAY;

        SyncReport first = sync.pull(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
        assertEquals(SyncReport.Outcome.UPDATED, first.outcome());
        assertTrue(first.ready());

        publishFuture(startV2);
        SyncReport second = sync.pull(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS + WarZoneFixtures.DAY);

        assertEquals("下一期提前发布后，这次刷新就要把它取进来", SyncReport.Outcome.UPDATED, second.outcome());
        assertEquals("预加载成功：本地已有下一期", 2L, cache.latest(WarZoneFixtures.PURPOSE).orElseThrow()
                .snapshotVersion());
        assertEquals("切换前仍用当期", 1L, second.readiness().effectiveVersion());

        Readiness atSwitch = cache.readiness(WarZoneFixtures.PURPOSE, startV2);
        assertEquals("切换时刻不需要再拉一次（预加载的意义）", Readiness.Status.READY, atSwitch.status());
        assertEquals(2L, atSwitch.effectiveVersion());
        assertEquals("摘要必须是发布侧那一份（本层不重算）",
                store.snapshotFor(WarZoneFixtures.PURPOSE, startV2).digest(),
                cache.snapshotFor(WarZoneFixtures.PURPOSE, startV2).digest());
    }

    @Test
    public void syncShouldReportFailureInsteadOfNotPublishedWhenTheServerIsGone() {
        publishCurrent();
        sync.pull(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS);
        server.close();

        SyncReport report = sync.pull(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS);

        assertEquals("连不上不能折成「没发布」", SyncReport.Outcome.FAILED, report.outcome());
        assertTrue(report.failed());
        assertTrue("失败原因要带 gRPC 状态或异常类名，实际：" + report.failure(),
                report.failure().contains("StatusRuntimeException") || report.failure().contains("UNAVAILABLE"));
        assertTrue("本地已加载的版本仍然可用（用旧数据 + 告警）", report.ready());
    }

    @Test
    public void pinnedVersionShouldBeFetchedOnDemandThroughTheSource() {
        publishCurrent();
        long startV2 = WarZoneFixtures.BASIS + 2 * WarZoneFixtures.DAY;
        publishFuture(startV2);

        WarZoneSnapshot pinned = sync.pullVersion(WarZoneFixtures.PURPOSE, 1L).orElseThrow();

        assertEquals("按固定版本启动：本地没有就去取，不退化成本地最新的 v2", 1L, pinned.snapshotVersion());
        assertEquals("pullVersion 只取要的那一份（顺手拉最新是 pull 的职责）", 1L,
                cache.latest(WarZoneFixtures.PURPOSE).orElseThrow().snapshotVersion());
    }

    private void publishCurrent() {
        PartitionPlan plan = WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4)));
        assertTrue(store.append(WarZoneFixtures.PURPOSE, plan, WarZoneFixtures.BASIS, -1L, 0L).published());
    }

    private void publishFuture(long startMs) {
        PartitionPlan plan = WarZoneFixtures.plan("2026-11-05", List.of(List.of(1), List.of(2, 3, 4)),
                WarZoneFixtures.directory(), startMs);
        assertTrue(store.append(WarZoneFixtures.PURPOSE, plan, startMs, -1L, 1L).published());
    }
}
