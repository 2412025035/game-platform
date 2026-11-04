package com.zyd.game.rpc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.rpc.core.RpcServer;

import io.grpc.Status;
import io.grpc.StatusRuntimeException;

/**
 * <b>真实 loopback 端到端（查询）</b>：起一个 netty gRPC 服务（端口由系统分配）+ 真实客户端。
 *
 * <p><b>为什么必须是真的端口</b>：只测编解码会漏掉整条最容易坏的链路 —— HTTP/2 帧、marshaller、
 * 状态码映射、deadline。RPC02 那五组实验证明过：「gRPC 与 netty 版本不匹配」在单元层面完全看不出来，
 * 只在真实握手时表现为客户端 {@code StatusRuntimeException: UNKNOWN}。
 *
 * <p><b>端口用 0</b>：固定端口会在并行构建时互相占用，表现为偶发 {@code UNAVAILABLE}。
 */
public class WarZoneQueryEndToEndTest {

    private static final long DEADLINE_MS = 5_000L;

    private TestWarZoneStore store;
    private RpcServer server;
    private WarZoneQueryClient client;

    @Before
    public void startServer() {
        store = new TestWarZoneStore();
        server = RpcServer.start(0, new WarZoneQueryService(store).bind());
        client = WarZoneQueryClient.connect("127.0.0.1", server.port(), DEADLINE_MS);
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
    public void publishedSnapshotShouldBeReadableOverTheWire() {
        PartitionPlan plan = publish(WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4))));

        WarZoneQueryClient.SnapshotReply byTime = client.snapshotAt(WarZoneFixtures.PURPOSE,
                WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
        assertTrue("按时刻查必须拿到，实际：" + byTime.status() + " / " + byTime.message(), byTime.ok());
        assertEquals("摘要必须与发布侧一致（两端不重算摘要）", plan.digest(), byTime.snapshot().digest());
        assertEquals(List.of(1, 2, 3, 4), WarZoneQueryClient.members(byTime.snapshot()));
        assertEquals(WarZoneFixtures.PERIOD, byTime.snapshot().periodKey());

        WarZoneQueryClient.SnapshotReply byVersion = client.snapshotOfVersion(WarZoneFixtures.PURPOSE, 1L);
        assertTrue(byVersion.ok());
        assertEquals("同一版本两种查法必须给出同一份内容",
                byTime.snapshot().warZones(), byVersion.snapshot().warZones());
    }

    @Test
    public void routeShouldReturnWarZoneAndCarryVersion() {
        publish(WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4))));

        WarZoneQueryClient.RouteReply routed = client.route(WarZoneFixtures.PURPOSE,
                WarZoneFixtures.BASIS + WarZoneFixtures.DAY, 3);
        assertEquals(WarZoneQueryClient.RouteReply.Status.OK, routed.status());
        assertTrue(routed.routed());
        assertEquals(1, routed.ref().groupIndex());
        assertEquals(WarZoneFixtures.PURPOSE, routed.ref().purpose());
        assertEquals("路由必须把版本号带回来（业务侧要原样带回，见 §8.5）", 1L, routed.snapshotVersion());
    }

    @Test
    public void excludedZoneShouldBeAStatusNotAnError() {
        // zoneId=4 在目录里是 CLOSED —— 这才叫「被排除」。显式名单少写一个 OPEN 服是 MISSING_ZONE
        // 错误（M02 加的守卫），不能拿来当「排除」的例子。
        PartitionPlan plan = WarZoneFixtures.plan(WarZoneFixtures.PERIOD,
                List.of(List.of(1, 2), List.of(3)), WarZoneFixtures.directoryWithClosedZone(4),
                WarZoneFixtures.BASIS);
        store.append(WarZoneFixtures.PURPOSE, plan, WarZoneFixtures.BASIS, -1L, 0L);

        WarZoneQueryClient.RouteReply excluded = client.route(WarZoneFixtures.PURPOSE,
                WarZoneFixtures.BASIS + WarZoneFixtures.DAY, 4);
        assertEquals("被排除是合法结果，不是 gRPC 错误",
                WarZoneQueryClient.RouteReply.Status.EXCLUDED, excluded.status());
        assertNull(excluded.ref());
    }

    @Test
    public void unpublishedPurposeShouldBeNotPublishedStatus() {
        WarZoneQueryClient.SnapshotReply reply = client.snapshotAt("cross_event", WarZoneFixtures.BASIS);
        assertEquals(WarZoneQueryClient.SnapshotReply.Status.NOT_PUBLISHED, reply.status());
        assertNull("没有版本时不能返回一个空快照", reply.snapshot());
        assertTrue("原因要人可读，实际：" + reply.message(),
                reply.message().contains("没有可用的已发布战区版本"));
    }

    @Test
    public void unknownVersionShouldNotFallBackToLatest() {
        publish(WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4))));
        WarZoneQueryClient.SnapshotReply reply = client.snapshotOfVersion(WarZoneFixtures.PURPOSE, 99L);
        assertEquals(WarZoneQueryClient.SnapshotReply.Status.VERSION_NOT_FOUND, reply.status());
        assertNull("版本不存在时不能退化成「用最新版本」", reply.snapshot());
        assertTrue(reply.message().contains("不要退化成"));
    }

    @Test
    public void twoClientsAndTheServerShouldSeeTheSameDigest() {
        publish(WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4))));
        try (WarZoneQueryClient second = WarZoneQueryClient.connect("127.0.0.1", server.port(), DEADLINE_MS)) {
            long atMs = WarZoneFixtures.BASIS + WarZoneFixtures.DAY;
            WarZoneSnapshot fromServer = store.snapshotFor(WarZoneFixtures.PURPOSE, atMs);
            WarZoneSnapshot fromFirst = client.snapshotAt(WarZoneFixtures.PURPOSE, atMs).snapshot();
            WarZoneSnapshot fromSecond = second.snapshotAt(WarZoneFixtures.PURPOSE, atMs).snapshot();

            assertEquals(fromServer.digest(), fromFirst.digest());
            assertEquals(fromServer.digest(), fromSecond.digest());
            assertEquals(fromServer.warZones(), fromFirst.warZones());
            for (int zoneId : List.of(1, 2, 3, 4)) {
                assertEquals(fromServer.warZoneOf(zoneId), fromFirst.warZoneOf(zoneId));
                assertEquals(fromServer.warZoneOf(zoneId), fromSecond.warZoneOf(zoneId));
            }
        }
    }

    @Test
    public void futureVersionShouldNotBeEffectiveBeforeItsStart() {
        publish(WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4))));
        long startV2 = WarZoneFixtures.BASIS + 2 * WarZoneFixtures.DAY;
        PartitionPlan v2 = WarZoneFixtures.plan("2026-11-05", List.of(List.of(1), List.of(2, 3, 4)),
                WarZoneFixtures.directory(), WarZoneFixtures.BASIS + 2 * WarZoneFixtures.DAY);
        assertTrue(store.append(WarZoneFixtures.PURPOSE, v2, startV2, -1L, 1L).published());

        assertEquals("提前发布不能让新版本立刻生效", 1L,
                client.snapshotAt(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS + WarZoneFixtures.DAY)
                        .snapshot().snapshotVersion());
        assertEquals(2L, client.snapshotAt(WarZoneFixtures.PURPOSE, startV2).snapshot().snapshotVersion());
    }

    @Test
    public void historyAndRevisionShouldBeReadableOverTheWire() {
        publish(WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4))));

        assertEquals("从未发布过时修订号是 0，发布一次变 1", 1L,
                client.currentRevision(WarZoneFixtures.PURPOSE));
        assertEquals("没发布过的用途也是 0（正常值，不是错误）", 0L, client.currentRevision("cross_event"));

        List<WarZoneSnapshot> inRange = client.history(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS,
                WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
        assertEquals(1, inRange.size());
        assertEquals(1L, inRange.get(0).snapshotVersion());

        assertTrue("区间外没有记录是正常结论，不能当成「服务坏了」",
                client.history(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS - 10 * WarZoneFixtures.DAY,
                        WarZoneFixtures.BASIS - 5 * WarZoneFixtures.DAY).isEmpty());
    }

    @Test
    public void emptyHistoryRangeShouldBeInvalidArgument() {
        try {
            client.history(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS, WarZoneFixtures.BASIS);
            fail("空区间是调用方参数错误：toMs <= fromMs 会让「区间内有哪些」这个问题没有意义");
        } catch (StatusRuntimeException expected) {
            assertEquals(Status.Code.INVALID_ARGUMENT, expected.getStatus().getCode());
            assertTrue(expected.getStatus().getDescription().contains("区间必须非空"));
        }
    }

    private PartitionPlan publish(PartitionPlan plan) {
        PublishResult result = store.append(WarZoneFixtures.PURPOSE, plan, WarZoneFixtures.BASIS, -1L, 0L);
        assertTrue("用例前置：发布必须成功，实际：" + result.reason(), result.published());
        return plan;
    }
}