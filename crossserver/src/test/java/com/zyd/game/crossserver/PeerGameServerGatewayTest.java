package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.PeerResult;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.usermail.MailDeliverCalls;
import com.zyd.game.rpc.usermail.MailDeliverCodec;
import com.zyd.game.rpc.usermail.MailDeliverReply;
import com.zyd.game.rpc.usermail.MailDeliverRequest;

/**
 * 回源网关对着<b>真实 gRPC 对端</b>的三种结论（通道 A / B / C），以及「不可达」这一条。
 *
 * <p><b>为什么起真服务而不是替身</b>：这段代码最容易错的不是分支判断，而是
 * 「线格式 / 操作名 / 结论映射」三者之间的一致性 —— 用替身会把它们全部绕过，
 * 用例全绿也说明不了跨服真能投出去。
 *
 * <p><b>它钉住的四条</b>：
 * <ol>
 *   <li>通道 A：DELIVERED / DUPLICATE / REJECTED 三种结论可区分，且幂等键真的送到了对端；</li>
 *   <li>不可达（没配地址 / 端口没人听）必须折成 {@code UNREACHABLE} 且<b>不抛异常</b> ——
 *       抛出去会让业务线程死掉，而当成功会让奖品消失；</li>
 *   <li>通道 B：对端拒绝要让 future 异常完成并带原因码，不能折成「成功」；</li>
 *   <li>通道 C：对端不在也要静默丢弃（可丢语义）。</li>
 * </ol>
 */
public class PeerGameServerGatewayTest {

    private static final String NODE_ID = "cross-1";

    private RpcServer server;

    private PeerGameServerGateway gateway;

    /** 收到的邮件请求（对端视角）。 */
    private final AtomicReference<MailDeliverRequest> received = new AtomicReference<>();

    /** 收到的上下文（对端视角）。 */
    private final AtomicReference<Map<String, String>> receivedContext = new AtomicReference<>(Map.of());

    /** 通道 C 收到的次数。 */
    private final List<String> notifications = new ArrayList<>();

    private final CountDownLatch notifyLatch = new CountDownLatch(1);

    /** 记下的日志（验证「不可达要留痕」）。 */
    private final List<String> events = new ArrayList<>();

    @Before
    public void startPeer() {
        Map<String, PeerCallHandler> handlers = new LinkedHashMap<>();
        handlers.put(MailDeliverCalls.OPERATION, call -> {
            receivedContext.set(call.context());
            MailDeliverRequest request = (MailDeliverRequest) new MailDeliverCodec()
                    .decodeRequest(call.payload())[0];
            received.set(request);
            if ("already-sent".equals(request.sourceCommandId())) {
                return PeerResult.of(new MailDeliverCodec().encodeReply(MailDeliverReply.duplicate()));
            }
            if ("no-mailbox".equals(request.sourceCommandId())) {
                throw new PeerCallRejectedException("MAIL_DISABLED",
                        "该玩家所在分片没有邮箱（检查 user_z 是否已建）");
            }
            return PeerResult.of(new MailDeliverCodec().encodeReply(MailDeliverReply.delivered(4242L)));
        });
        handlers.put("user.item.grant", call -> {
            receivedContext.set(call.context());
            return PeerResult.of(call.payload());
        });
        handlers.put("user.item.grant.reject", call -> {
            throw new PeerCallRejectedException("ITEM_SCOPE_DENIED", "该区服不允许发这个物品");
        });
        handlers.put("activity.progress", call -> {
            synchronized (notifications) {
                notifications.add(new String(call.payload(), java.nio.charset.StandardCharsets.UTF_8));
            }
            notifyLatch.countDown();
            return PeerResult.of(new byte[0]);
        });
        server = RpcServer.start(0, new PeerCallServer(handlers).bind());
        gateway = new PeerGameServerGateway(
                GameServerEndpoints.of(Map.of(1, new GameServerEndpoint("127.0.0.1", server.port())), null),
                3_000L, NODE_ID, new RecordingLogSink(events));
    }

    @After
    public void stopPeer() {
        if (gateway != null) {
            gateway.close();
        }
        if (server != null) {
            server.close();
        }
    }

    private static MailDeliverRequest mail(String commandId) {
        return new MailDeliverRequest(10086L, commandId, "ACTIVITY", "跨服结算", "恭喜", "prop:9001:1", 0L);
    }

    @Test
    public void deliveredMailShouldReturnMailIdAndCarryCommandIdToPeer() {
        MailDelivery delivery = gateway.deliverMail(1, mail("cross:activity_a:2026-W50:settle:10086"));

        assertEquals(MailDelivery.Outcome.DELIVERED, delivery.outcome());
        assertEquals(4242L, delivery.mailId());
        assertTrue("投递成功必须算已结算", delivery.settled());
        assertEquals("幂等键必须原样送到对端（对端靠它判重）",
                "cross:activity_a:2026-W50:settle:10086", received.get().sourceCommandId());
        assertEquals("ACTIVITY", received.get().mailType());
        assertEquals("跨服结算", received.get().title());
        assertEquals("prop:9001:1", received.get().attachments());
        assertEquals("10086", receivedContext.get().get("crossserver.userId"));
        assertEquals("1", receivedContext.get().get("crossserver.zoneId"));
        assertEquals(NODE_ID, receivedContext.get().get("crossserver.nodeId"));
    }

    @Test
    public void duplicateShouldBeNormalResultNotFailure() {
        MailDelivery delivery = gateway.deliverMail(1, mail("already-sent"));

        assertEquals(MailDelivery.Outcome.DUPLICATE, delivery.outcome());
        assertEquals(0L, delivery.mailId());
        assertTrue("幂等命中不用再发：当成失败会重复投递", delivery.settled());
    }

    @Test
    public void businessRejectionShouldBeRejectedWithReasonCode() {
        MailDelivery delivery = gateway.deliverMail(1, mail("no-mailbox"));

        assertEquals(MailDelivery.Outcome.REJECTED, delivery.outcome());
        assertTrue("原因码要带回，否则运维不知道是邮箱没建还是被关掉：" + delivery.detail(),
                delivery.detail().contains("MAIL_DISABLED"));
        assertFalse(delivery.settled());
    }

    @Test
    public void unknownZoneShouldBeUnreachableAndNeverThrow() {
        MailDelivery delivery = gateway.deliverMail(999, mail("cross:activity_a:2026-W50:x:10086"));

        assertEquals(MailDelivery.Outcome.UNREACHABLE, delivery.outcome());
        assertFalse("不可达绝不能算已投递", delivery.settled());
        assertTrue("不可达必须留痕（要能看出是配置问题）", events.contains(PeerGameServerGateway.EVENT_UNREACHABLE));
    }

    @Test
    public void deadPortShouldBeUnreachableInsteadOfThrowing() throws IOException {
        int deadPort = freePort();
        PeerGameServerGateway deadGateway = new PeerGameServerGateway(
                GameServerEndpoints.of(Map.of(1, new GameServerEndpoint("127.0.0.1", deadPort)), null),
                500L, NODE_ID, new RecordingLogSink(events));
        try {
            MailDelivery delivery = deadGateway.deliverMail(1, mail("cross:activity_a:2026-W50:dead:10086"));
            assertEquals(MailDelivery.Outcome.UNREACHABLE, delivery.outcome());
            assertFalse(delivery.settled());
        } finally {
            deadGateway.close();
        }
    }

    @Test
    public void callUserActionShouldReturnReplyPayloadOnSuccess() {
        byte[] payload = new byte[]{1, 2, 3};

        byte[] reply = await(gateway.callUserAction(1, 10086L, "cmd-1", "user.item.grant", payload));

        assertEquals("通道 B 的成功就是「拿到对端载荷」", 3, reply.length);
        assertEquals("10086", receivedContext.get().get("crossserver.userId"));
        assertEquals("cmd-1", receivedContext.get().get("crossserver.commandId"));
    }

    @Test
    public void callUserActionShouldFailFutureWithReasonCodeOnRejection() {
        try {
            await(gateway.callUserAction(1, 10086L, "cmd-2", "user.item.grant.reject", new byte[0]));
            fail("对端拒绝必须让 future 异常完成：折成成功会让调用方以为已经扣费");
        } catch (RuntimeException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            assertTrue("必须能区分「业务拒绝」与「不知道结果」，实际：" + cause,
                    cause instanceof PeerGameServerGateway.PeerActionRejectedException);
            PeerGameServerGateway.PeerActionRejectedException rejected =
                    (PeerGameServerGateway.PeerActionRejectedException) cause;
            assertEquals(PeerStatus.REJECTED, rejected.status());
            assertEquals("ITEM_SCOPE_DENIED", rejected.reason());
        }
    }

    @Test
    public void callUserActionShouldFailFutureWhenZoneUnknown() {
        try {
            await(gateway.callUserAction(999, 10086L, "cmd-3", "user.item.grant", new byte[0]));
            fail("没有地址就发不出去，必须异常完成");
        } catch (RuntimeException expected) {
            assertTrue(expected.getMessage().contains("999") || (expected.getCause() != null
                    && expected.getCause().getMessage().contains("999")));
        }
    }

    @Test
    public void notifyShouldReachPeerAndBeSilentWhenItCannot() throws InterruptedException {
        gateway.notify(1, "activity.progress", "60".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertTrue("通知要真的发出去（用例等 3 秒）", notifyLatch.await(3, TimeUnit.SECONDS));
        assertEquals(List.of("60"), notifications);

        // 对端不在 / 区服没配：都不许抛
        gateway.notify(999, "activity.progress", new byte[0]);
        int deadPort = 0;
        try {
            deadPort = freePort();
        } catch (IOException e) {
            fail("拿不到空闲端口：" + e.getMessage());
        }
        PeerGameServerGateway deadGateway = new PeerGameServerGateway(
                GameServerEndpoints.of(Map.of(1, new GameServerEndpoint("127.0.0.1", deadPort)), null),
                300L, NODE_ID, new RecordingLogSink(events));
        try {
            deadGateway.notify(1, "activity.progress", new byte[0]);
        } finally {
            deadGateway.close();
        }
    }

    @Test
    public void clientsShouldBeReusedPerEndpoint() {
        gateway.deliverMail(1, mail("cross:a:b:c:1"));
        gateway.deliverMail(1, mail("cross:a:b:c:2"));
        gateway.deliverMail(1, mail("cross:a:b:c:3"));

        assertEquals("同一地址只建一条连接（否则每次回源都要握手）", 1, gateway.clientCount());
    }

    @Test
    public void closeShouldBeIdempotentAndDropClients() {
        gateway.deliverMail(1, mail("cross:a:b:c:4"));
        assertEquals(1, gateway.clientCount());

        gateway.close();
        gateway.close();

        assertEquals(0, gateway.clientCount());
    }

    @Test
    public void invalidArgumentsShouldFailFast() {
        try {
            gateway.deliverMail(0, mail("cross:a:b:c:5"));
            fail("zoneId=0 说明上游把区服弄丢了，必须当场报错而不是去查一个不存在的地址");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("zoneId"));
        }
        try {
            gateway.callUserAction(1, 0L, "cmd", "user.item.grant", new byte[0]);
            fail("userId 必须为正");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("userId"));
        }
        try {
            gateway.callUserAction(1, 10086L, " ", "user.item.grant", new byte[0]);
            fail("没有幂等键就没有重试判据");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("commandId"));
        }
    }

    // ------------------------------------------------------------------ 工具

    private static byte[] await(java.util.concurrent.CompletableFuture<byte[]> future) {
        try {
            return future.get(5, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw new RuntimeException("future 失败：" + e.getCause(), e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("被中断", e);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new RuntimeException("等 5 秒还没结论", e);
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** 只记事件名的日志出口（验证「不可达要留痕」）。 */
    private static final class RecordingLogSink implements LogSink {

        private final List<String> events;

        private RecordingLogSink(List<String> events) {
            this.events = events;
        }

        @Override
        public void log(LogLevel level, String event, Map<String, Object> fields) {
            synchronized (events) {
                events.add(event);
            }
        }
    }
}
