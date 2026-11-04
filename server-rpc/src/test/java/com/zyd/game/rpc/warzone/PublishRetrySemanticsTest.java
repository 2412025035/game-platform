package com.zyd.game.rpc.warzone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.WarZonePublicationService;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.rpc.core.RpcServer;

import io.grpc.ForwardingServerCall;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

/**
 * <b>响应丢失后的重试语义</b>（任务书 §10.7 RPC03 的验收项之一）。
 *
 * <p><b>为什么必须单独测</b>：服务端<b>已经提交</b>、响应在网络上丢了，客户端只知道「失败了」。
 * 如果重试会产生第二个版本，后果是同一周期有两个生效版本，而两侧日志都显示「成功」。
 * 正常路径的端到端测不到它，必须真的把响应吞掉。
 *
 * <p><b>怎么模拟</b>：用一个 {@link ServerInterceptor} 包住 {@code PublishWarZone} ——
 * 业务 handler 照常执行（真的写进存储），但 {@code sendMessage} 被吞掉、
 * {@code close} 改成 {@code UNAVAILABLE}。客户端看到的就是「失败但服务端可能已执行」。
 *
 * <p><b>契约要求</b>（{@code WarZoneRepository#append}）：<b>先判幂等，再判乐观锁</b>。
 * 否则重试手里还是旧修订号，会一直拿到 {@code conflict}。
 */
public class PublishRetrySemanticsTest {

    private static final long DEADLINE_MS = 5_000L;

    private final AtomicInteger lossesLeft = new AtomicInteger();
    private TestWarZoneStore store;
    private RpcServer server;
    private WarZonePublishClient publisher;
    private WarZoneQueryClient reader;

    @Before
    public void startServer() {
        store = new TestWarZoneStore();
        WarZonePublicationService publication = new WarZonePublicationService() {
            @Override
            public PartitionPlan preview(WarZoneRule rule, ZoneDirectorySnapshot directory, long basisMs) {
                return WarZonePartitionCalculator.plan(rule, directory, basisMs);
            }

            @Override
            public PublishResult publish(String purpose, PartitionPlan plan, long effectiveFromMs,
                                         long effectiveToMs, long expectedRevision, String operator, PublishMode mode) {
                return store.append(purpose, plan, effectiveFromMs, effectiveToMs, expectedRevision, operator, mode);
            }
        };
        server = RpcServer.startWithInterceptors(0, List.of(new LostResponseInterceptor(lossesLeft)),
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
    public void lostResponseThenRetryShouldNotCreateSecondVersion() {
        PartitionPlan plan = WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4)));
        lossesLeft.set(1);

        try {
            publisher.publish(plan, WarZoneFixtures.BASIS, -1L, 0L, "gm#1234");
            fail("响应被吞掉时客户端必须看到失败（否则这条用例什么也没验证）");
        } catch (StatusRuntimeException expected) {
            assertEquals("模拟的是「响应丢失」，不是「服务端拒绝」",
                    Status.Code.UNAVAILABLE, expected.getStatus().getCode());
        }

        // 服务端其实已经提交了 —— 这正是「客户端不知道写没写」的真实状态。
        assertEquals("前置：服务端确实写入了一次", 1,
                store.history(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS,
                        WarZoneFixtures.BASIS + WarZoneFixtures.DAY).size());
        assertEquals(1L, store.latest(WarZoneFixtures.PURPOSE).orElseThrow().snapshotVersion());

        // 客户端手里还是 revision=0，直接重试同一份内容。
        PublishResult retried = publisher.publish(plan, WarZoneFixtures.BASIS, -1L, 0L, "gm#1234");

        assertFalse("重试不能产生新版本", retried.published());
        assertEquals("重试必须拿回第一次分配到的版本号", 1L, retried.snapshotVersion());
        assertEquals("存储里仍然只能有一个版本", 1,
                store.history(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS,
                        WarZoneFixtures.BASIS + WarZoneFixtures.DAY).size());
        assertEquals(1L, store.currentRevision(WarZoneFixtures.PURPOSE));
        assertEquals("内容摘要必须还是那份", plan.digest(),
                reader.snapshotAt(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS + WarZoneFixtures.DAY)
                        .snapshot().digest());
    }

    @Test
    public void retryWithDifferentContentShouldStillConflict() {
        publisher.publish(WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4))),
                WarZoneFixtures.BASIS, -1L, 0L, "gm#1234");

        PartitionPlan other = WarZoneFixtures.plan("2026-11-04", List.of(List.of(1), List.of(2, 3, 4)),
                WarZoneFixtures.directory(), WarZoneFixtures.BASIS + WarZoneFixtures.DAY);
        PublishResult conflict = publisher.publish(other, WarZoneFixtures.BASIS + WarZoneFixtures.DAY, -1L, 0L,
                "gm#1234");

        assertFalse("内容不同就必须走乐观锁，不能靠幂等绕过", conflict.published());
        assertEquals(1L, conflict.revision());
        assertTrue(conflict.reason().contains("修订号已变化"));
    }

    @Test
    public void repeatedIdenticalPublishShouldAlwaysReturnTheSameVersion() {
        PartitionPlan plan = WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4)));
        for (int i = 0; i < 3; i++) {
            PublishResult result = publisher.publish(plan, WarZoneFixtures.BASIS, -1L, 0L, "gm#1234");
            if (i == 0) {
                assertTrue("第一次是真发布", result.published());
            } else {
                assertFalse("第 " + (i + 1) + " 次必须命中幂等", result.published());
            }
            assertEquals("版本号必须始终是第一次分配的那个", 1L, result.snapshotVersion());
        }
        assertEquals(1, store.history(WarZoneFixtures.PURPOSE, WarZoneFixtures.BASIS,
                WarZoneFixtures.BASIS + WarZoneFixtures.DAY).size());
    }

    @Test
    public void reconnectShouldStillSeePublishedState() {
        PartitionPlan plan = WarZoneFixtures.plan(List.of(List.of(1, 2), List.of(3, 4)));
        publisher.publish(plan, WarZoneFixtures.BASIS, -1L, 0L, "gm#1234");
        String digest = reader.snapshotAt(WarZoneFixtures.PURPOSE,
                WarZoneFixtures.BASIS + WarZoneFixtures.DAY).snapshot().digest();

        // 断线重连：状态在服务端，不在连接上。
        reader.close();
        reader = WarZoneQueryClient.connect("127.0.0.1", server.port(), DEADLINE_MS);

        assertEquals(digest, reader.snapshotAt(WarZoneFixtures.PURPOSE,
                WarZoneFixtures.BASIS + WarZoneFixtures.DAY).snapshot().digest());
        assertEquals(1L, reader.snapshotOfVersion(WarZoneFixtures.PURPOSE, 1L).snapshot().snapshotVersion());
    }

    /** 把前 N 次 {@code PublishWarZone} 的响应吞掉，并以 {@code UNAVAILABLE} 关闭。 */
    private static final class LostResponseInterceptor implements ServerInterceptor {

        private final AtomicInteger lossesLeft;

        private LostResponseInterceptor(AtomicInteger lossesLeft) {
            this.lossesLeft = lossesLeft;
        }

        @Override
        public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
                                                                     Metadata headers,
                                                                     ServerCallHandler<ReqT, RespT> next) {
            boolean drop = call.getMethodDescriptor().getFullMethodName()
                    .equals(WarZoneMethods.PUBLISH.getFullMethodName())
                    && lossesLeft.getAndDecrement() > 0;
            if (!drop) {
                return next.startCall(call, headers);
            }
            ServerCall<ReqT, RespT> swallowing =
                    new ForwardingServerCall.SimpleForwardingServerCall<ReqT, RespT>(call) {
                        @Override
                        public void sendMessage(RespT message) {
                            // 业务 handler 已经执行完（真的写进存储），这里只把响应丢掉。
                        }

                        @Override
                        public void close(Status status, Metadata trailers) {
                            super.close(Status.UNAVAILABLE.withDescription("模拟响应丢失（服务端已执行）"),
                                    trailers);
                        }
                    };
            return next.startCall(swallowing, headers);
        }
    }
}