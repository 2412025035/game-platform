package com.zyd.game.gameserver.peer;

import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.usermail.MailSendCalls;
import com.zyd.game.rpc.usermail.MailSendCodec;
import com.zyd.game.rpc.usermail.MailSendReply;
import com.zyd.game.rpc.usermail.MailSendRequest;
import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.Assert.*;

/**
 * GM 直发邮件的多节点转发：入口进程看不到别的节点的区服路由表，靠 {@link PeerMailSendForwarder}
 * 按拓扑转给收件人所属节点。
 */
public class PeerMailSendForwarderTest {

    private static final long USER = 180000001L;
    private static final long DAY = 86_400_000L;

    private RpcServer serverB;
    private RpcServer serverA;

    private static MailSendRequest request() {
        return new MailSendRequest("k", USER, "alice", "COMPENSATION", "SYSTEM",
                "t", "b", "currency:1:5", System.currentTimeMillis() + DAY);
    }

    /**
     * 客户端视角：带口令经入口节点调一次 {@code user.mail.send}。
     */
    private static PeerCallReply callEntry(int entryPort) throws Exception {
        byte[] payload = new MailSendCodec().encodeRequest(new Object[]{request()});
        try (PeerCallClient client = PeerCallClient.connect("127.0.0.1", entryPort, 3_000L)) {
            return client.call(MailSendCalls.OPERATION, Map.of("token", "secret"), payload);
        }
    }

    @After
    public void stopServers() {
        if (serverA != null) {
            serverA.close();
        }
        if (serverB != null) {
            serverB.close();
        }
    }

    @Test
    public void localOwnerIsDeliveredLocallyWithoutRouting() {
        List<Long> consulted = new ArrayList<>();
        List<String> sent = new ArrayList<>();
        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> true,
                userId -> {
                    consulted.add(userId);
                    return List.of("127.0.0.1:1");
                },
                (peer, req) -> {
                    sent.add(peer);
                    return MailSendReply.delivered(1L);
                });

        assertTrue("本机路由表能查到库别名时应本地投递", forwarder.forward(request()).isEmpty());
        assertTrue("本地归自己就不应再查跨进程路由", consulted.isEmpty());
        assertTrue(sent.isEmpty());
    }

    @Test
    public void remoteRequestIsForwardedUnchangedToOwnerPeer() {
        MailSendRequest request = request();
        MailSendRequest[] seen = new MailSendRequest[1];
        String[] peerSeen = new String[1];
        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> false,
                userId -> List.of("127.0.0.1:60232"),
                (peer, req) -> {
                    peerSeen[0] = peer;
                    seen[0] = req;
                    return MailSendReply.delivered(7L);
                });

        Optional<MailSendReply> reply = forwarder.forward(request);

        assertEquals("127.0.0.1:60232", peerSeen[0]);
        assertSame("转发的必须是原请求（operator/reason/sourceCommandId 不能丢或重算）", request, seen[0]);
        assertEquals("gm:k:180000001", seen[0].sourceCommandId());
        assertTrue(reply.isPresent());
        assertTrue(reply.get().delivered());
        assertEquals(7L, reply.get().mailId());
    }

    @Test
    public void routeFailureIsRejectedNotLocalFallback() {
        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> false,
                userId -> {
                    throw new UserCallRouter.NoRouteException("NO_ROUTE",
                            "userId=" + userId + " 的单元 nodeId 未回填");
                },
                (peer, req) -> {
                    fail("路由解析失败时不应发出任何转发");
                    return MailSendReply.delivered(1L);
                });

        Optional<MailSendReply> reply = forwarder.forward(request());

        assertTrue(reply.isPresent());
        assertFalse(reply.get().delivered());
        assertEquals("NO_ROUTE", reply.get().reason());
        assertTrue(reply.get().message().contains("nodeId"));
    }

    @Test
    public void transportFailureIsUnknownNotRejected() {
        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> false,
                userId -> List.of("127.0.0.1:1"),
                (peer, req) -> {
                    throw new IllegalStateException("connect refused");
                });

        try {
            forwarder.forward(request());
            fail("传输失败必须抛出（GM 记 UNKNOWN 按原 requestKey 重试），不能折成 REJECTED");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("requestKey"));
            assertTrue(expected.getMessage().contains("connect refused"));
        }
    }

    @Test
    public void crossNodeForwardingRoundTripsThroughRealGrpcOnce() throws Exception {
        List<String> deliveredAtB = new ArrayList<>();
        List<String> deliveredAtA = new ArrayList<>();
        Map<String, String> context = Map.of("token", "secret");

        // 节点 B 收到转发后本地投递；deliveryB 记录被投递的 sourceCommandId 与关键字段
        Map<String, PeerCallHandler> handlersB = PeerMailSendOperation.bind(
                () -> Optional.of((commandId, draft) -> {
                    deliveredAtB.add(commandId + "|" + draft.operator() + "|" + draft.reason());
                    return Optional.of(12L);
                }), "secret", null);
        serverB = RpcServer.start(0, new PeerCallServer(handlersB).bind());

        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> false,
                userId -> List.of("127.0.0.1:" + serverB.port()),
                PeerMailSendForwarder.grpcSender(new UserCallConfig(List.of(), 3_000L, "secret")));
        Map<String, PeerCallHandler> handlersA = PeerMailSendOperation.bind(
                () -> Optional.of((commandId, draft) -> {
                    deliveredAtA.add(commandId);
                    return Optional.of(1L);
                }), "secret", forwarder);
        serverA = RpcServer.start(0, new PeerCallServer(handlersA).bind());

        MailSendRequest request = request();
        byte[] payload = new MailSendCodec().encodeRequest(new Object[]{request});
        PeerCallReply reply;
        try (PeerCallClient client = PeerCallClient.connect("127.0.0.1", serverA.port(), 3_000L)) {
            reply = client.call(MailSendCalls.OPERATION, context, payload);
        }

        assertEquals("入口节点应把转发应答原样回给 GM：" + reply.message(), PeerStatus.OK, reply.status());
        MailSendReply decoded = (MailSendReply) new MailSendCodec().decodeReply(reply.payload());
        assertTrue("归属节点应投递成功，实际应答：" + decoded, decoded.delivered());
        assertEquals("mailId 必须来自真正落库的归属节点", 12L, decoded.mailId());
        assertTrue("入口节点不应本地投递", deliveredAtA.isEmpty());
        assertEquals("归属节点只应投递一次", List.of("gm:k:180000001|alice|COMPENSATION"), deliveredAtB);
    }

    @Test
    public void ownerNodeFailureSurfacesAsFailedNotBusinessRejection() throws Exception {
        Map<String, PeerCallHandler> handlersB = PeerMailSendOperation.bind(
                () -> Optional.of((commandId, draft) -> {
                    throw new IllegalStateException("写分片失败");
                }), "secret", null);
        serverB = RpcServer.start(0, new PeerCallServer(handlersB).bind());

        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> false,
                userId -> List.of("127.0.0.1:" + serverB.port()),
                PeerMailSendForwarder.grpcSender(new UserCallConfig(List.of(), 3_000L, "secret")));
        Map<String, PeerCallHandler> handlersA = PeerMailSendOperation.bind(
                () -> Optional.of((commandId, draft) -> Optional.of(1L)), "secret", forwarder);
        serverA = RpcServer.start(0, new PeerCallServer(handlersA).bind());

        byte[] payload = new MailSendCodec().encodeRequest(new Object[]{request()});
        PeerCallReply reply;
        try (PeerCallClient client = PeerCallClient.connect("127.0.0.1", serverA.port(), 3_000L)) {
            reply = client.call(MailSendCalls.OPERATION, Map.of("token", "secret"), payload);
        }

        assertEquals("归属节点执行失败是结果未知，必须回 FAILED 让 GM 按原 key 重试（不能回 REJECTED）："
                        + reply.status() + " " + reply.reason() + " " + reply.message(),
                PeerStatus.FAILED, reply.status());
    }

    @Test
    public void emptyCandidatesFallsBackToLocalDelivery() {
        List<Long> consulted = new ArrayList<>();
        List<String> sent = new ArrayList<>();
        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> false,
                userId -> {
                    consulted.add(userId);
                    return List.of();
                },
                (peer, req) -> {
                    sent.add(peer);
                    return MailSendReply.delivered(1L);
                });

        Optional<MailSendReply> reply = forwarder.forward(request());

        assertTrue("路由返回空候选 = 归属本机，应交回调用方本地投递", reply.isEmpty());
        assertEquals("路由应问过收件人", List.of(USER), consulted);
        assertTrue("空候选不应发到任何对端", sent.isEmpty());
    }

    @Test
    public void ownerNodeRejectionMapsToPeerRejectedReply() throws Exception {
        // 对端 token 与本端不一致：入口能连上，但归属节点在业务前拒绝（REJECTED/BAD_TOKEN）。
        Map<String, PeerCallHandler> handlersB = PeerMailSendOperation.bind(
                () -> Optional.empty(), "other-secret", null);
        serverB = RpcServer.start(0, new PeerCallServer(handlersB).bind());

        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> false,
                userId -> List.of("127.0.0.1:" + serverB.port()),
                PeerMailSendForwarder.grpcSender(new UserCallConfig(List.of(), 3_000L, "secret")));
        Map<String, PeerCallHandler> handlersA = PeerMailSendOperation.bind(
                () -> Optional.of((commandId, draft) -> Optional.of(1L)), "secret", forwarder);
        serverA = RpcServer.start(0, new PeerCallServer(handlersA).bind());

        PeerCallReply reply = callEntry(serverA.port());

        assertEquals("入口应回 OK 传输结论（对端业务拒绝在载荷里）：" + reply.message(),
                PeerStatus.OK, reply.status());
        MailSendReply decoded = (MailSendReply) new MailSendCodec().decodeReply(reply.payload());
        assertFalse("对端拒绝不是投递成功", decoded.delivered());
        assertEquals("对端业务拒绝应折成 PEER_REJECTED 业务应答", "PEER_REJECTED", decoded.reason());
        assertTrue("应带回对端状态与原因码：" + decoded.message(),
                decoded.message().contains("REJECTED") && decoded.message().contains("BAD_TOKEN"));
    }

    @Test
    public void ownerNodeUnsupportedOperationMapsToPeerRejectedReply() throws Exception {
        // 归属节点没有注册 user.mail.send（部署缺件 / 旧版本）：回 UNSUPPORTED，同样映射成 PEER_REJECTED。
        serverB = RpcServer.start(0, new PeerCallServer(Map.<String, PeerCallHandler>of()).bind());

        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> false,
                userId -> List.of("127.0.0.1:" + serverB.port()),
                PeerMailSendForwarder.grpcSender(new UserCallConfig(List.of(), 3_000L, "secret")));
        Map<String, PeerCallHandler> handlersA = PeerMailSendOperation.bind(
                () -> Optional.of((commandId, draft) -> Optional.of(1L)), "secret", forwarder);
        serverA = RpcServer.start(0, new PeerCallServer(handlersA).bind());

        PeerCallReply reply = callEntry(serverA.port());

        assertEquals("入口应回 OK 传输结论（业务拒绝在载荷里）：" + reply.message(),
                PeerStatus.OK, reply.status());
        MailSendReply decoded = (MailSendReply) new MailSendCodec().decodeReply(reply.payload());
        assertFalse("对端不支持不是投递成功", decoded.delivered());
        assertEquals("对端不支持应折成 PEER_REJECTED 业务应答", "PEER_REJECTED", decoded.reason());
        assertTrue("应带回对端状态与已知操作清单：" + decoded.message(),
                decoded.message().contains("UNSUPPORTED"));
    }

    @Test
    public void candidateFailoverTriesNextPeerInOrder() {
        MailSendRequest request = request();
        List<String> attempts = new ArrayList<>();
        List<MailSendRequest> sentRequests = new ArrayList<>();
        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> false,
                userId -> List.of("127.0.0.1:1", "127.0.0.1:2"),
                (peer, req) -> {
                    attempts.add(peer);
                    sentRequests.add(req);
                    if ("127.0.0.1:1".equals(peer)) {
                        throw new IllegalStateException("first down");
                    }
                    return MailSendReply.delivered(9L);
                });

        Optional<MailSendReply> reply = forwarder.forward(request);

        assertEquals("候选必须按路由返回的顺序逐个尝试", List.of("127.0.0.1:1", "127.0.0.1:2"), attempts);
        assertTrue("切换候选后应拿到成功应答：" + reply, reply.isPresent() && reply.get().delivered());
        assertEquals("mailId 应来自真正成功的候选", 9L, reply.get().mailId());
        assertEquals("换候选不重算请求", 2, sentRequests.size());
        assertSame("两次发送必须是同一个请求实例", request, sentRequests.get(0));
        assertSame("两次发送必须是同一个请求实例", request, sentRequests.get(1));
    }

    @Test
    public void allCandidatesFailingThrowsWithLastCause() {
        List<String> attempts = new ArrayList<>();
        IllegalStateException last = new IllegalStateException("second down");
        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> false,
                userId -> List.of("127.0.0.1:1", "127.0.0.1:2"),
                (peer, req) -> {
                    attempts.add(peer);
                    if ("127.0.0.1:1".equals(peer)) {
                        throw new IllegalStateException("first down");
                    }
                    throw last;
                });

        try {
            forwarder.forward(request());
            fail("全部候选失败必须抛异常（结果未知，GM 按原 requestKey 重试），不能回空走本地或回 REJECTED");
        } catch (IllegalStateException expected) {
            assertTrue("异常消息应提示按原 requestKey 重试：" + expected.getMessage(),
                    expected.getMessage().contains("requestKey"));
            assertTrue("异常消息应带最后一个失败原因：" + expected.getMessage(),
                    expected.getMessage().contains("second down"));
            assertSame("cause 应为最后一个候选的失败", last, expected.getCause());
        }
        assertEquals("两个候选都应被尝试过", List.of("127.0.0.1:1", "127.0.0.1:2"), attempts);
    }

    @Test
    public void malformedPeerFailsBeforeConnect() {
        PeerMailSendForwarder.PeerSender sender = PeerMailSendForwarder.grpcSender(
                new UserCallConfig(List.of(), 1_000L, "secret"));

        for (String peer : List.of("127.0.0.1", "127.0.0.1:", ":60232")) {
            try {
                sender.send(peer, request());
                fail("非法 peer 应在连接前被拒：" + peer);
            } catch (IllegalArgumentException expected) {
                assertTrue("消息应指出 host:port 形式：" + expected.getMessage(),
                        expected.getMessage().contains("host:port"));
            } catch (Exception e) {
                fail("非法 peer 应抛 IllegalArgumentException，实际：" + e);
            }
        }
        try {
            sender.send("127.0.0.1:notaport", request());
            fail("非数字端口应在解析端口时失败");
        } catch (NumberFormatException expected) {
            // 端口解析失败即可，不要求包装成统一说明
        } catch (Exception e) {
            fail("非数字端口应抛 NumberFormatException，实际：" + e);
        }

        // 经转发器：候选地址非法仍是「结果未知」（GM 记 UNKNOWN 按原键重试），不是确定拒绝。
        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> false,
                userId -> List.of("127.0.0.1"),
                sender);
        try {
            forwarder.forward(request());
            fail("候选地址非法时转发必须失败（GM 记 UNKNOWN），不能当成确定拒绝");
        } catch (IllegalStateException expected) {
            assertTrue("外层消息应提示按原 requestKey 重试：" + expected.getMessage(),
                    expected.getMessage().contains("requestKey"));
            assertTrue("cause 应为 IllegalArgumentException：" + expected.getCause(),
                    expected.getCause() instanceof IllegalArgumentException);
            assertTrue("cause 消息应指出 host:port 形式：" + expected.getCause().getMessage(),
                    expected.getCause().getMessage().contains("host:port"));
        }
    }
}
