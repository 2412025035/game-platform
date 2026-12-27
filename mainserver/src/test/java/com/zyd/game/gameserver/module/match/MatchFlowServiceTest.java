package com.zyd.game.gameserver.module.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.gameserver.compat.PbResponseSender;
import com.zyd.game.gameserver.module.room.PeerRoomPushOperation;
import com.zyd.game.gameserver.module.room.RoomLifecycleIntegrationTest;
import com.zyd.game.misc.room.core.RoomCommands;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufDescriptorPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.rpc.match.MatchCalls;
import com.zyd.game.rpc.match.MatchFoundCodec;
import com.zyd.game.rpc.match.MatchFoundNotice;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomCreateCodec;
import com.zyd.game.rpc.match.RoomCreateReply;
import com.zyd.game.rpc.match.RoomCreateRequest;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerResult;
import com.zyd.game.rpc.peer.PeerStatus;

/**
 * {@link MatchFlowService} / {@link PeerMatchOperation}：{@code match.found} → {@code room.create}
 * → 绑定映射 → {@code 2_103} 推送，以及 {@code 2_104} 回执。
 */
public class MatchFlowServiceTest {

    private static final long ALICE = 100L;
    private static final long BOB = 101L;
    private static final long CAROL = 102L;

    @BeforeClass
    public static void loadProtocol() throws IOException {
        Path room = protoRoot("room", "room.proto");
        ProtobufMappingPool.instance.loadFiles(room.resolve("mapping").resolve("room.xml").toString());
        // 描述符池整体替换：一次载入仓库全部 .ds（出票编码需要 room_ticket.ds）。
        ProtobufDescriptorPool.instance.loadFiles(protoDir().toString());
    }

    private static Path protoDir() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && dir != null; depth++) {
            for (Path candidate : List.of(dir.resolve("proto"), dir.resolve("game-platform").resolve("proto"))) {
                if (Files.isDirectory(candidate)) {
                    return candidate;
                }
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到 proto 目录");
    }

    @Test
    public void matchFoundCreatesRoomBindsUserAndPushes2x103() {
        FakeGateway gateway = new FakeGateway();
        List<Sent> sent = new ArrayList<>();
        MatchFlowService flow = new MatchFlowService(() -> gateway, userId -> user(userId),
                (cmd, message, target) -> sent.add(new Sent(cmd, message, target)), silentLog());

        flow.onMatchFound(notice("m-1", "doudizhu"), ALICE);

        assertEquals("应以 matchId 幂等调用 room.create", 1, gateway.calls.size());
        Call call = gateway.calls.get(0);
        assertEquals(RoomCalls.PURPOSE, call.purpose);
        assertEquals("建房按成员所在区服路由", 11, call.zoneId);
        assertEquals(RoomCalls.OPERATION_CREATE, call.operation);
        RoomCreateRequest req = (RoomCreateRequest) new RoomCreateCodec().decodeRequest(call.payload)[0];
        assertEquals("m-1", req.matchId());
        assertEquals("doudizhu", req.roomType());
        assertEquals("房主取成员里 userId 最小（列表第一个）", ALICE, req.ownerUserId());

        MatchFlowService.Binding binding = flow.bindingOf(ALICE).orElseThrow();
        assertEquals("doudizhu-1", binding.roomId());
        assertEquals("doudizhu", binding.roomType());
        assertEquals(5L, binding.leaseEpoch());
        MatchResultRouteAssert parsed = MatchResultRouteAssert.parse(binding.route());
        assertEquals(RoomCalls.PURPOSE, parsed.purpose);
        assertEquals(0, parsed.groupIndex);
        assertEquals("cross-1", parsed.ownerNodeId);

        assertEquals(1, sent.size());
        Sent push = sent.get(0);
        assertEquals(RoomCommands.MATCH_RESULT, push.cmd);
        assertEquals(ALICE, ((User) push.target).getId());
        assertEquals("doudizhu-1", push.message.getString("roomId"));
        assertEquals("doudizhu", push.message.getString("roomType"));
        assertEquals(MatchCalls.LINK_MODE_GATEWAY, push.message.getString("linkMode"));
        assertEquals(binding.route(), push.message.getString("route"));
        assertEquals(List.of(ALICE, BOB, CAROL), push.message.getList("userIds"));
    }

    @Test
    public void offlineUserStillBindsButGetsNoPush() {
        FakeGateway gateway = new FakeGateway();
        List<Sent> sent = new ArrayList<>();
        MatchFlowService flow = new MatchFlowService(() -> gateway, userId -> null,
                (cmd, message, target) -> sent.add(new Sent(cmd, message, target)), silentLog());
        flow.onMatchFound(notice("m-2", "doudizhu"), ALICE);
        assertTrue(flow.bindingOf(ALICE).isPresent());
        assertTrue("离线不缓存 2_103（重连后客户端重新进房）", sent.isEmpty());
    }

    @Test
    public void unknownUserInNoticeIsIgnored() {
        FakeGateway gateway = new FakeGateway();
        MatchFlowService flow = new MatchFlowService(() -> gateway, userId -> user(userId),
                (cmd, message, target) -> { }, silentLog());
        flow.onMatchFound(notice("m-3", "doudizhu"), 999L);
        assertTrue(gateway.calls.isEmpty());
        assertFalse(flow.bindingOf(999L).isPresent());
    }

    @Test
    public void createFailureDoesNotBindOrPush() {
        FakeGateway gateway = new FakeGateway();
        gateway.failCreate = true;
        List<Sent> sent = new ArrayList<>();
        MatchFlowService flow = new MatchFlowService(() -> gateway, userId -> user(userId),
                (cmd, message, target) -> sent.add(new Sent(cmd, message, target)), silentLog());
        flow.onMatchFound(notice("m-4", "doudizhu"), ALICE);
        assertFalse(flow.bindingOf(ALICE).isPresent());
        assertTrue(sent.isEmpty());
    }

    @Test
    public void matchAckPushes2x104WithStatusAndPosition() {
        List<Sent> sent = new ArrayList<>();
        MatchFlowService flow = new MatchFlowService(() -> null, userId -> user(userId),
                (cmd, message, target) -> sent.add(new Sent(cmd, message, target)), silentLog());
        flow.pushMatchAck(ALICE, "doudizhu", "QUEUED", 2);
        flow.pushMatchAck(ALICE, "doudizhu", "CANCELLED", 0);
        assertEquals(2, sent.size());
        assertEquals(RoomCommands.MATCH_ACK, sent.get(0).cmd);
        assertEquals("QUEUED", sent.get(0).message.getString("status"));
        assertEquals(2, sent.get(0).message.getInt("position"));
        assertEquals("CANCELLED", sent.get(1).message.getString("status"));
        assertEquals(0, sent.get(1).message.getInt("position"));
    }

    @Test
    public void peerOperationHandlesMatchFoundWithUserIdContext() {
        FakeGateway gateway = new FakeGateway();
        List<Sent> sent = new ArrayList<>();
        MatchFlowService flow = new MatchFlowService(() -> gateway, userId -> user(userId),
                (cmd, message, target) -> sent.add(new Sent(cmd, message, target)), silentLog());
        byte[] payload = new MatchFoundCodec().encode(notice("m-5", "doudizhu"));
        PeerCall call = new PeerCall(MatchCalls.MATCH_FOUND_EVENT, Map.of(
                PeerRoomPushOperation.CONTEXT_USER_ID, Long.toString(BOB)), payload);
        PeerResult result = PeerMatchOperation.handle(call, flow);
        assertEquals(0, result.payload().length);
        assertEquals("应按上下文里的目标玩家建房", 12, gateway.calls.get(0).zoneId);
        assertNotNull(flow.bindingOf(BOB).orElse(null));
        assertEquals(1, sent.size());
        assertEquals(BOB, ((User) sent.get(0).target).getId());
    }

    @Test
    public void peerOperationDropsMalformedPayloadWithoutThrowing() {
        FakeGateway gateway = new FakeGateway();
        MatchFlowService flow = new MatchFlowService(() -> gateway, userId -> user(userId),
                (cmd, message, target) -> { }, silentLog());
        PeerCall call = new PeerCall(MatchCalls.MATCH_FOUND_EVENT, Map.of(
                PeerRoomPushOperation.CONTEXT_USER_ID, Long.toString(BOB)), new byte[] {1, 2, 3});
        PeerResult result = PeerMatchOperation.handle(call, flow);
        assertEquals(0, result.payload().length);
        assertTrue(gateway.calls.isEmpty());
    }

    @Test
    public void matchFoundIssuesOneTimeTicketForOnlineUser() {
        FakeGateway gateway = new FakeGateway();
        List<Sent> sent = new ArrayList<>();
        FakeTicketRedis redis = new FakeTicketRedis();
        com.zyd.game.rpc.ticket.RoomTicketStore ticketStore =
                new com.zyd.game.rpc.ticket.RoomTicketStore(redis, () -> 1_000_000L, () -> "nonce-ticket-0001");
        MatchFlowService flow = new MatchFlowService(() -> gateway, userId -> user(userId),
                (cmd, message, target) -> sent.add(new Sent(cmd, message, target)), silentLog(), ticketStore, 120);

        flow.onMatchFound(notice("m-t1", "doudizhu"), ALICE);

        MatchFlowService.Binding binding = flow.bindingOf(ALICE).orElseThrow();
        assertEquals("票据 nonce 记进绑定表", "nonce-ticket-0001", binding.ticketNonce());
        assertEquals(Integer.valueOf(120), redis.ttls.get("roomticket:nonce-ticket-0001"));
        com.zyd.game.rpc.ticket.RoomTicketStore.Consumption consumed = ticketStore.consume(binding.ticketNonce());
        assertTrue("在线玩家应拿到一张可消费的票", consumed.accepted());
        assertEquals(ALICE, consumed.ticket().userId());
        assertEquals("doudizhu-1", consumed.ticket().roomId());
        assertEquals("票绑定签发时的租约代次", 5L, consumed.ticket().leaseEpoch());
        assertEquals(1_000_000L + 120_000L, consumed.ticket().expireAtMs());
        assertEquals("路径 A 的 2_103 与绑定不受影响", 1, sent.size());
    }

    @Test
    public void ticketIssueFailureDoesNotBlockBindingOrPush2x103() {
        FakeGateway gateway = new FakeGateway();
        List<Sent> sent = new ArrayList<>();
        FakeTicketRedis redis = new FakeTicketRedis();
        redis.failSetex = true;
        com.zyd.game.rpc.ticket.RoomTicketStore ticketStore =
                new com.zyd.game.rpc.ticket.RoomTicketStore(redis, () -> 1_000_000L, () -> "nonce-ticket-0001");
        MatchFlowService flow = new MatchFlowService(() -> gateway, userId -> user(userId),
                (cmd, message, target) -> sent.add(new Sent(cmd, message, target)), silentLog(), ticketStore, 120);

        flow.onMatchFound(notice("m-t2", "doudizhu"), ALICE);

        MatchFlowService.Binding binding = flow.bindingOf(ALICE).orElseThrow();
        assertEquals("出票失败：绑定里的票据为空，路径 A 继续", "", binding.ticketNonce());
        assertEquals("2_103 仍要推给在线玩家", 1, sent.size());
    }

    @Test
    public void offlineUserGetsNoTicket() {
        FakeGateway gateway = new FakeGateway();
        FakeTicketRedis redis = new FakeTicketRedis();
        com.zyd.game.rpc.ticket.RoomTicketStore ticketStore =
                new com.zyd.game.rpc.ticket.RoomTicketStore(redis, () -> 1_000_000L, () -> "nonce-ticket-0001");
        MatchFlowService flow = new MatchFlowService(() -> gateway, userId -> null,
                (cmd, message, target) -> { }, silentLog(), ticketStore, 120);

        flow.onMatchFound(notice("m-t3", "doudizhu"), ALICE);

        assertEquals("", flow.bindingOf(ALICE).orElseThrow().ticketNonce());
        assertTrue("离线玩家不签票（重连后按需重签）", redis.values.isEmpty());
    }

    // ------------------------------------------------------------------ 夹具

    private static MatchFoundNotice notice(String matchId, String roomType) {
        return new MatchFoundNotice(matchId, roomType, MatchCalls.LINK_MODE_GATEWAY,
                List.of(new MatchFoundNotice.Member(ALICE, 11),
                        new MatchFoundNotice.Member(BOB, 12),
                        new MatchFoundNotice.Member(CAROL, 13)));
    }

    private static User user(long userId) {
        return RoomLifecycleIntegrationTest.fakeUser(userId);
    }

    private static com.zyd.game.base.util.LogSink silentLog() {
        return (LogLevel level, String event, Map<String, Object> fields) -> { };
    }

    private record Sent(String cmd, Message message, SessionIdentifier target) {
    }

    private record Call(String purpose, int zoneId, String operation, byte[] payload) {
    }

    private static final class FakeGateway implements MatchFlowService.Gateway {

        final List<Call> calls = new ArrayList<>();
        boolean failCreate;

        @Override
        public PeerCallReply call(String purpose, int zoneId, String operation, byte[] payload) {
            calls.add(new Call(purpose, zoneId, operation, payload));
            if (failCreate) {
                return new PeerCallReply(PeerStatus.REJECTED, "NOT_OWNER", new byte[0], "", Map.of());
            }
            return new PeerCallReply(PeerStatus.OK, "", new RoomCreateCodec().encodeReply(
                    new RoomCreateReply(true, "doudizhu-1", "OK")), "", Map.of());
        }

        @Override
        public Optional<MatchFlowService.RouteInfo> route(String purpose, int zoneId) {
            return Optional.of(new MatchFlowService.RouteInfo(RoomCalls.PURPOSE, 3L, 0, "cross-1", 5L));
        }
    }

    /** 只实现票据存储用到的命令的假 Redis。 */
    private static final class FakeTicketRedis implements com.zyd.game.redis.RedisNode {

        final Map<String, String> values = new HashMap<>();
        final Map<String, Integer> ttls = new HashMap<>();
        boolean failSetex;

        @Override
        public String setex(String key, String value, int seconds) {
            if (failSetex) {
                throw new IllegalStateException("redis down");
            }
            values.put(key, value);
            ttls.put(key, seconds);
            return "OK";
        }

        @Override
        public String getDel(String key) {
            return values.remove(key);
        }

        @Override
        public Long del(String key) {
            return values.remove(key) == null ? 0L : 1L;
        }

        @Override
        public String get(String key) {
            return values.get(key);
        }

        @Override
        public String set(String key, String value) {
            values.put(key, value);
            return "OK";
        }

        @Override
        public boolean compareAndSet(String key, String expected, String newValue, int ttlSeconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean compareAndDeleteBoth(String primaryKey, String secondaryKey, String expected) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Long incr(String key) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Long expire(String key, int seconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String mset(Map<String, String> keyValues) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
        }
    }

    /** 轻量断言助手：直接复用生产解析器，避免测试自写一遍解析逻辑。 */
    private record MatchResultRouteAssert(String purpose, int groupIndex, String ownerNodeId) {
        static MatchResultRouteAssert parse(String text) {
            var route = com.zyd.game.rpc.match.MatchResultRoute.parse(text).orElseThrow();
            return new MatchResultRouteAssert(route.purpose(), route.groupIndex(), route.ownerNodeId());
        }
    }

    private static Path protoRoot(String module, String protoFile) {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        Path relative = Path.of("proto", "com", "zyd", "game", "gameserver", "module", module);
        Path underPlatform = Path.of("game-platform").resolve(relative);
        for (int depth = 0; depth < 6 && dir != null; depth++) {
            for (Path candidate : List.of(dir.resolve(relative), dir.resolve(underPlatform))) {
                if (Files.isRegularFile(candidate.resolve(protoFile))) {
                    return candidate;
                }
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到 " + module + " 协议目录（从 user.dir 向上找 proto/...）");
    }
}
