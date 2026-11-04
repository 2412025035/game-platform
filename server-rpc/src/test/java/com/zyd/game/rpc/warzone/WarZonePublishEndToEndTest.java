package com.zyd.game.rpc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.WarZonePublicationService;
import com.zyd.game.rpc.core.RpcServer;

import io.grpc.StatusRuntimeException;

/**
 * <b>真实 loopback 端到端（发布）</b>：同一端口同时挂读服务与写服务（受控发布角色就是既读又写的进程），
 * 客户端<b>通过 gRPC 发布</b>、再<b>通过 gRPC 读回</b>。
 *
 * <p><b>为什么必须两个面一起起</b>：只测写面返回 true 说明不了任何事 —— 真正的风险是
 * 「发布成功了，但读出来的内容不是那份」。所以每条用例都以「读回的内容 / 摘要」为判据。
 */
public class WarZonePublishEndToEndTest {

    private static final long DEADLINE_MS = 5_000L;

    private TestWarZoneStore store;
    private RpcServer server;
    private WarZonePublishClient publisher;
    private WarZoneQueryClient reader;

    @Before
    public void startServer() {
        store = new TestWarZoneStore();
        // 发布服务自带一份实现：人工 / 自动共用同一个入口这条不变量，
        // 靠「这里只有 publish 一条实现」体现。
        WarZonePublicationService publication = new WarZonePublicationService() {
            @Override
            public PartitionPlan preview(com.zyd.game.misc.warzone.WarZoneRule rule,
                                         com.zyd.game.misc.zone.ZoneDirectorySnapshot directory, long basisMs) {
                return com.zyd.game.misc.warzone.WarZonePartitionCalculator.plan(rule, directory, basisMs);
            }

            @Override
            public PublishResult publish(String purpose, PartitionPlan plan, long effectiveFromMs,
                                         long effectiveToMs, long expectedRevision, String operator, PublishMode mode) {
                return store.append(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision, operator, mode);
            }
        };
        server = RpcServer.start(0,
                new WarZoneQueryService(store).bind(),
                new WarZonePublishService(publication).bind());
        publisher = WarZonePublishClient.connect("127.0.0.1", server.port(), DEADLINE_MS);
        reader = WarZoneQueryClient.connect("127.0.0.1", server.port(), DEADLINE_MS);
    }

    @After
    public void stopServer() {
        if (publisher != null) {
            publisher.close();
        }
        if (reader != null) {
            reader.close();
        }
        if (server != null) {
            server.close();
        }
    }

    @Test
    public void publishedOverGrpcShouldBeReadableOverGrpc() {
        PartitionPlan plan = WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4)));

        PublishResult published = publisher.publish(plan, WarZoneFixtures.BASIS, -1L, 0L, "gm#1234");
        assertTrue("发布必须成功，实际：" + published.reason(), published.published());
        assertEquals(1L, published.snapshotVersion());

        WarZoneQueryClient.SnapshotReply readBack = reader.snapshotAt(WarZoneFixtures.PURPOSE,
                WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
        assertTrue("发布后必须能读回，实际：" + readBack.status(), readBack.ok());
        assertEquals("读回的摘要必须与发布的摘要一致（两端都不重算）",
                plan.digest(), readBack.snapshot().digest());
        assertEquals(List.of(1, 2, 3, 4), WarZoneQueryClient.members(readBack.snapshot()));
    }

    @Test
    public void staleRevisionShouldBeConflictNotError() {
        publisher.publish(WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4))),
                WarZoneFixtures.BASIS, -1L, 0L, "gm#1234");

        PartitionPlan other = WarZoneFixtures.plan("2026-11-04", List.of(List.of(1), List.of(2, 3, 4)),
                WarZoneFixtures.directory(), WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
        PublishResult conflict = publisher.publish(other, WarZoneFixtures.BASIS + WarZoneFixtures.DAY, -1L, 0L,
                "gm#5678");

        assertFalse("修订号过期必须拒绝写入", conflict.published());
        assertEquals("冲突要带回当前修订号，避免调用方再查一次", 1L, conflict.revision());
        assertTrue("原因要人可读，实际：" + conflict.reason(), conflict.reason().contains("修订号已变化"));
        assertEquals("冲突后存储不能被改动", 1L,
                store.latest(WarZoneFixtures.PURPOSE).orElseThrow().snapshotVersion());
    }

    @Test
    public void futureVersionShouldNotBeEffectiveBeforeItsStart() {
        publisher.publish(WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4))),
                WarZoneFixtures.BASIS, -1L, 0L, "gm#1234");
        long startV2 = WarZoneFixtures.BASIS + 2 * WarZoneFixtures.DAY;
        PartitionPlan v2 = WarZoneFixtures.plan("2026-11-05", List.of(List.of(1), List.of(2, 3, 4)),
                WarZoneFixtures.directory(), WarZoneFixtures.BASIS + 2 * WarZoneFixtures.DAY);

        PublishResult published = publisher.publish(v2, startV2, -1L, 1L, "gm#1234");
        assertTrue("提前发布未来版本必须成功，实际：" + published.reason(), published.published());
        assertEquals("提前发布不能让新版本立刻生效", 1L,
                reader.snapshotAt(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS + WarZoneFixtures.DAY)
                        .snapshot().snapshotVersion());
        assertEquals(2L, reader.snapshotAt(WarZoneFixtures.PURPOSE, startV2).snapshot().snapshotVersion());
    }

    @Test
    public void blankOperatorShouldBeRejectedLocally() {
        PartitionPlan plan = WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4)));
        try {
            publisher.publish(plan, WarZoneFixtures.BASIS, -1L, 0L, "  ");
            org.junit.Assert.fail("操作来源为空必须在客户端就被拒绝（不必等一个来回）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("操作来源不能为空"));
        }
    }

    @Test
    public void emptyEffectiveWindowShouldBeRejectedLocally() {
        PartitionPlan plan = WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4)));
        try {
            publisher.publish(plan, WarZoneFixtures.BASIS, WarZoneFixtures.BASIS, 0L, "gm#1234");
            org.junit.Assert.fail("空生效区间必须在客户端就被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("生效区间必须非空"));
        }
    }

    @Test
    public void backdatedPublishShouldBeRejectedAsInvalidArgument() {
        publisher.publish(WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4))),
                WarZoneFixtures.BASIS, -1L, 0L, "gm#1234");
        PartitionPlan other = WarZoneFixtures.plan("2026-11-04", List.of(List.of(1), List.of(2, 3, 4)),
                WarZoneFixtures.directory(), WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
        try {
            // 倒填历史：服务端 EffectiveWindows 会拒绝，映射成 INVALID_ARGUMENT（调用方参数问题）
            publisher.publish(other, WarZoneFixtures.BASIS - WarZoneFixtures.DAY, -1L, 1L, "gm#1234");
            org.junit.Assert.fail("倒填历史必须被拒绝");
        } catch (StatusRuntimeException expected) {
            assertEquals(io.grpc.Status.Code.INVALID_ARGUMENT, expected.getStatus().getCode());
            assertTrue("原因要带两个时间点，实际：" + expected.getStatus().getDescription(),
                    expected.getStatus().getDescription().contains("新版本生效起点必须晚于上一版本"));
        }
    }
}