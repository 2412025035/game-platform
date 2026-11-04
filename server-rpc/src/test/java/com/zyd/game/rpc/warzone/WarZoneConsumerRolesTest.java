package com.zyd.game.rpc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.WarZonePublicationService;
import com.zyd.game.misc.warzone.sync.Readiness;
import com.zyd.game.misc.warzone.sync.SyncReport;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.warzone.consumer.WarZoneCrossServerRole;
import com.zyd.game.rpc.warzone.consumer.WarZoneGameServerRole;
import com.zyd.game.rpc.warzone.consumer.WarZoneGmRole;

/**
 * 三个消费者角色（游戏服 / 跨服 / GM）的<b>真实 loopback 端到端</b>：真端口 + 真客户端 + 内存仓储。
 *
 * <p><b>为什么角色必须有端到端用例</b>：这三个类的价值全在「客户端 + 缓存 + 节拍 + 日志」的组合上，
 * 单独测任何一个协作者都证明不了它们装对了。特别是游戏服的「预加载下一期」——
 * 它依赖 {@code latest} 语义、{@code WarZoneNodeCache} 的开放终点衔接、以及刷新时机三件事同时成立，
 * 任何一件错都表现为「预加载了但切换没发生」（不报错但用错版本）。
 *
 * <p><b>刷新间隔给 1 小时</b>：周期任务在本用例生命周期内不会自己触发，所以每一轮的时机都由
 * 用例显式 {@code refresh()} 决定 —— 否则断言会与后台线程赛跑。
 */
public class WarZoneConsumerRolesTest {

    private static final long DEADLINE_MS = 5_000L;
    private static final long NEVER_FIRES_MS = 3_600_000L;
    private static final String OPERATOR = "gm:alice#T-1024";

    private TestWarZoneStore store;
    private RpcServer server;
    private WarZoneQueryClient queryClient;
    private WarZonePublishClient publisher;
    private RecordingSink sink;

    @Before
    public void startServer() {
        store = new TestWarZoneStore();
        sink = new RecordingSink();
        WarZonePublicationService publication = new WarZonePublicationService() {
            @Override
            public PartitionPlan preview(WarZoneRule rule, ZoneDirectorySnapshot directory, long basisMs) {
                return WarZonePartitionCalculator.plan(rule, directory, basisMs);
            }

            @Override
            public PublishResult publish(String purpose, PartitionPlan plan, long effectiveFromMs,
                                         long effectiveToMs, long expectedRevision, String operator,
                                         PublishMode mode) {
                return store.append(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision,
                        operator, mode);
            }
        };
        server = RpcServer.start(0,
                new WarZoneQueryService(store).bind(),
                new WarZonePublishService(publication).bind());
        queryClient = WarZoneQueryClient.connect("127.0.0.1", server.port(), DEADLINE_MS);
        publisher = WarZonePublishClient.connect("127.0.0.1", server.port(), DEADLINE_MS);
    }

    @After
    public void stopServer() {
        if (publisher != null) {
            publisher.close();
        }
        if (queryClient != null) {
            queryClient.close();
        }
        if (server != null) {
            server.close();
        }
    }

    // ------------------------------------------------------------------ 游戏服

    @Test
    public void gameServerRoleShouldRefreshThenAnswerLocally() {
        publishV1(List.of(List.of(1, 2), List.of(3, 4)));
        try (WarZoneGameServerRole role = gameServerRole()) {
            SyncReport first = role.start();
            assertEquals("首轮必须拉到东西", SyncReport.Outcome.UPDATED, first.outcome());
            assertEquals(1L, role.loadedVersion());

            Readiness readiness = role.readiness(WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
            assertEquals(Readiness.Status.READY, readiness.status());
            assertEquals("就绪后必须能回答归属，且与权威一致", 1,
                    role.warZoneOf(WarZoneFixtures.BASIS + WarZoneFixtures.DAY, 3).groupIndex());
            assertTrue("每轮刷新都要发一条结构化日志（大板按 event 聚合）",
                    sink.hasEvent(WarZoneGameServerRole.EVENT_REFRESH));
        }
    }

    @Test
    public void gameServerRoleShouldPreloadTheNextPeriodBeforeItTakesEffect() {
        publishV1(List.of(List.of(1, 2), List.of(3, 4)));
        long startV2 = WarZoneFixtures.BASIS + 2 * WarZoneFixtures.DAY;
        publishV2(startV2, List.of(List.of(1), List.of(2, 3, 4)));

        try (WarZoneGameServerRole role = gameServerRole()) {
            role.start();
            assertEquals("刷新拉的是 latest，所以未来版本也必须在本地", 2L, role.loadedVersion());
            assertEquals("新版本生效前，生效中的仍是上一期", 1L,
                    role.snapshotAt(WarZoneFixtures.BASIS + WarZoneFixtures.DAY).snapshotVersion());
            assertEquals("到了起点就切换（开放终点必须被衔接，否则永远用上一期）", 2L,
                    role.snapshotAt(startV2).snapshotVersion());
            assertEquals("切换后归属也要跟着变", 0, role.warZoneOf(startV2, 1).groupIndex());
            assertTrue("窗口期内必须补拉「此刻生效的那一份」，否则重启后答不出「现在」",
                    sink.hasEvent(WarZoneGameServerRole.EVENT_BACKFILL));
        }
    }

    @Test
    public void gameServerRoleShouldKeepServingOldDataWhenTheSourceIsGone() {
        publishV1(List.of(List.of(1, 2), List.of(3, 4)));
        try (WarZoneGameServerRole role = gameServerRole()) {
            role.start();
            server.close();
            server = null;

            SyncReport failed = role.refresh();
            assertTrue("服务端没了必须报 FAILED，不能折成「没发布」", failed.failed());
            assertEquals(SyncReport.Outcome.FAILED, failed.outcome());
            assertEquals(1L, role.failedRefreshCount());
            assertTrue("刷新挂了但本地仍有可用数据：ready 与 failed 是两件事", failed.readiness().ready());
            assertEquals(1L, role.snapshotAt(WarZoneFixtures.BASIS + WarZoneFixtures.DAY).snapshotVersion());
            assertTrue("失败要留痕（WARN + 独立事件名，便于只对失败告警）",
                    sink.hasEvent(WarZoneGameServerRole.EVENT_REFRESH_FAILED));
        }
    }

    // ------------------------------------------------------------------ 跨服

    @Test
    public void crossServerRoleShouldPinOneVersionAndRejectOthers() {
        publishV1(List.of(List.of(1, 2), List.of(3, 4)));
        long startV2 = WarZoneFixtures.BASIS + 2 * WarZoneFixtures.DAY;
        publishV2(startV2, List.of(List.of(1), List.of(2, 3, 4)));

        WarZoneCrossServerRole role = WarZoneCrossServerRole.pin(queryClient, WarZoneFixtures.PURPOSE, 1L, sink);
        assertEquals(1L, role.snapshotVersion());
        assertEquals(List.of(1, 2, 3, 4), role.members());
        assertEquals("路由必须带上所用版本", 1L, role.route(3).snapshotVersion());
        assertEquals(1, role.route(3).ref().groupIndex());
        assertTrue("钉版本要留痕（事后核对「跨服当时用的哪一版」只能靠它）",
                sink.hasEvent(WarZoneCrossServerRole.EVENT_PINNED));

        role.verifyVersion(1L);
        try {
            role.verifyVersion(2L);
            fail("跨服不能自动跟随新版本：同一活动会跨版本，且两边都不报错");
        } catch (IllegalStateException expected) {
            assertTrue("报错要带上两个版本号，实际：" + expected.getMessage(),
                    expected.getMessage().contains("消息带 2") && expected.getMessage().contains("钉死 1"));
        }
    }

    @Test
    public void crossServerRoleShouldRefuseToPinAMissingVersion() {
        publishV1(List.of(List.of(1, 2), List.of(3, 4)));
        try {
            WarZoneCrossServerRole.pin(queryClient, WarZoneFixtures.PURPOSE, 99L, sink);
            fail("版本不存在时必须拒绝启动，不能退化成「用最新版本」");
        } catch (IllegalStateException expected) {
            assertTrue("要说明为什么不能退化，实际：" + expected.getMessage(),
                    expected.getMessage().contains("按版本启动会变成按当前启动"));
        }
    }

    // ------------------------------------------------------------------ GM

    @Test
    public void gmRoleShouldShowNotPublishedAsEmptyInsteadOfThrowing() {
        WarZoneGmRole gm = gmRole();
        assertTrue(gm.latest().isEmpty());
        assertTrue(gm.effectiveAt(WarZoneFixtures.BASIS).isEmpty());
        assertTrue(gm.history(WarZoneFixtures.BASIS, WarZoneFixtures.BASIS + WarZoneFixtures.DAY).isEmpty());
        assertEquals(0L, gm.currentRevision());
    }

    @Test
    public void gmRoleShouldPreviewDiffAgainstTheLatestVersion() {
        publishV1(List.of(List.of(1, 2), List.of(3, 4)));
        WarZoneGmRole gm = gmRole();

        assertEquals(1L, gm.latest().orElseThrow().snapshotVersion());
        PartitionPlan next = WarZoneFixtures.plan("2026-11-04", List.of(List.of(1), List.of(2, 3, 4)),
                WarZoneFixtures.directory(), WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
        assertFalse("改过划分就必须有差异", gm.previewDiff(next).empty());
        assertTrue("同内容重算必须得到空差异（两处口径不能漂移）",
                gm.previewDiff(WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4)))).empty());
        assertEquals("区间内发布过的版本必须列得出来（GM 页面的历史列表）", 1,
                gm.history(WarZoneFixtures.BASIS, WarZoneFixtures.BASIS + WarZoneFixtures.DAY).size());
    }

    @Test
    public void gmRoleShouldPublishWithTheRevisionItReadAndRecordTheOperator() {
        publishV1(List.of(List.of(1, 2), List.of(3, 4)));
        WarZoneGmRole gm = gmRole();
        long revision = gm.currentRevision();
        assertEquals(1L, revision);

        PartitionPlan next = WarZoneFixtures.plan("2026-11-04", List.of(List.of(1), List.of(2, 3, 4)),
                WarZoneFixtures.directory(), WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
        WarZoneGmRole.ManualPublish manual = gm.publishManual(OPERATOR, next,
                WarZoneFixtures.BASIS + WarZoneFixtures.DAY, -1L, revision, false);

        assertTrue("修订号是读出来的，必须一次成功：" + manual.result().reason(),
                manual.result().published());
        assertEquals(2L, manual.result().snapshotVersion());
        assertEquals(OPERATOR, manual.operator());
        assertEquals("差异要相对发布前的版本算（GM 看到的与记录里的必须同源）",
                next.periodKey(), manual.diff().periodKey());

        Record publish = sink.firstEvent(WarZoneGmRole.EVENT_PUBLISH);
        assertNotNull("人工发布必须留痕（审计的主要数据源）", publish);
        assertEquals(OPERATOR, publish.fields.get("operator"));
        assertEquals(false, publish.fields.get("force"));
        assertEquals(true, publish.fields.get("published"));
    }

    @Test
    public void gmRoleShouldReportConflictInsteadOfRetryingWithAStaleRevision() {
        publishV1(List.of(List.of(1, 2), List.of(3, 4)));
        WarZoneGmRole gm = gmRole();

        PartitionPlan next = WarZoneFixtures.plan("2026-11-04", List.of(List.of(1), List.of(2, 3, 4)),
                WarZoneFixtures.directory(), WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
        WarZoneGmRole.ManualPublish manual = gm.publishManual(OPERATOR, next,
                WarZoneFixtures.BASIS + WarZoneFixtures.DAY, -1L, 0L, false);

        assertFalse("旧修订号必须冲突，不能重试到成功", manual.result().published());
        assertEquals("冲突要把当前修订号带回来（调用方据此重读再合并）", 1L, manual.result().revision());
        assertEquals("冲突时也要给出「本来要改什么」", next.periodKey(), manual.diff().periodKey());
    }

    @Test
    public void gmRoleShouldCarryTheForceFlagThroughToTheServer() {
        publishV1(List.of(List.of(1, 2), List.of(3, 4)));
        WarZoneGmRole gm = gmRole();

        PartitionPlan samePeriod = WarZoneFixtures.plan("2026-11-03", List.of(List.of(1), List.of(2, 3, 4)),
                WarZoneFixtures.directory(), WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
        gm.publishManual(OPERATOR, samePeriod, WarZoneFixtures.BASIS + WarZoneFixtures.DAY, -1L,
                gm.currentRevision(), true);

        Record publish = sink.firstEvent(WarZoneGmRole.EVENT_PUBLISH);
        assertNotNull(publish);
        assertEquals("强改必须能从日志里看出来（同期重发 / 生效期内替换）",
                true, publish.fields.get("force"));
    }

    @Test
    public void gmRoleShouldRejectABlankOperatorBeforeTouchingTheWire() {
        WarZoneGmRole gm = gmRole();
        PartitionPlan plan = WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4)));
        try {
            gm.publishManual("  ", plan, WarZoneFixtures.BASIS, -1L, 0L, false);
            fail("操作来源不能为空：发布记录要能回答「是谁改的」");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("操作来源不能为空"));
        }
    }

    // ------------------------------------------------------------------ 辅助

    private WarZoneGameServerRole gameServerRole() {
        return new WarZoneGameServerRole(queryClient,
                new WarZoneGameServerRole.Config(WarZoneFixtures.PURPOSE, NEVER_FIRES_MS), sink,
                () -> WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
    }

    private WarZoneGmRole gmRole() {
        return new WarZoneGmRole(queryClient, publisher, WarZoneFixtures.PURPOSE, sink);
    }

    private void publishV1(List<List<Integer>> groups) {
        PublishResult result = store.append(WarZoneFixtures.PURPOSE, WarZoneFixtures.plan(groups),
                WarZoneFixtures.BASIS, -1L, 0L);
        assertTrue("用例前置：v1 必须发布成功，实际：" + result.reason(), result.published());
    }

    private void publishV2(long startMs, List<List<Integer>> groups) {
        PartitionPlan v2 = WarZoneFixtures.plan("2026-11-04", groups, WarZoneFixtures.directory(),
                WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
        PublishResult result = store.append(WarZoneFixtures.PURPOSE, v2, startMs, -1L, 1L);
        assertTrue("用例前置：v2 必须发布成功，实际：" + result.reason(), result.published());
    }

    /** 记下所有结构化日志，供「事件名 + 字段」断言（大板契约就靠这些断言盯住）。 */
    private static final class RecordingSink implements LogSink {

        private final List<Record> records = new ArrayList<>();

        @Override
        public void log(LogLevel level, String event, Map<String, Object> fields) {
            records.add(new Record(level, event, fields));
        }

        boolean hasEvent(String event) {
            return firstEvent(event) != null;
        }

        Record firstEvent(String event) {
            for (Record record : records) {
                if (record.event.equals(event)) {
                    return record;
                }
            }
            return null;
        }
    }

    private record Record(LogLevel level, String event, Map<String, Object> fields) {
    }
}
