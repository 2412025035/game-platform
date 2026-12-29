package com.zyd.game.crossserver.room;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.Test;

import com.zyd.game.crossserver.FeatureLifecycleType;
import com.zyd.game.crossserver.GameServerGateway;
import com.zyd.game.crossserver.MailDelivery;
import com.zyd.game.crossserver.WarZoneUnit;
import com.zyd.game.crossserver.WarZoneUnitContext;
import com.zyd.game.crossserver.match.MatchModule;
import com.zyd.game.misc.match.MatchIntent;
import com.zyd.game.misc.match.MatchQueueStore;
import com.zyd.game.misc.match.RedisMatchQueueStore;
import com.zyd.game.misc.match.StoredMatchIntent;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.RoomLinks;
import com.zyd.game.misc.room.core.RoomMetrics;
import com.zyd.game.misc.room.core.SettlementOutcome;
import com.zyd.game.misc.room.core.TimerScheduler;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.rpc.match.MatchCalls;
import com.zyd.game.rpc.match.MatchFoundCodec;
import com.zyd.game.rpc.match.MatchFoundNotice;
import com.zyd.game.rpc.match.MatchJoinCodec;
import com.zyd.game.rpc.match.MatchJoinReply;
import com.zyd.game.rpc.match.MatchJoinRequest;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomCommandReply;
import com.zyd.game.rpc.match.RoomGameCommandCodec;
import com.zyd.game.rpc.match.RoomGameCommandRequest;
import com.zyd.game.rpc.match.RoomReadyCodec;
import com.zyd.game.rpc.match.RoomReadyRequest;
import com.zyd.game.rpc.match.RoomCreateCodec;
import com.zyd.game.rpc.match.RoomCreateReply;
import com.zyd.game.rpc.match.RoomCreateRequest;
import com.zyd.game.rpc.match.RoomEnterCodec;
import com.zyd.game.rpc.match.RoomEnterReply;
import com.zyd.game.rpc.match.RoomEnterRequest;
import com.zyd.game.rpc.match.RoomTicketEnterReply;
import com.zyd.game.rpc.ticket.RoomTicketStore;

/**
 * <b>匹配 → 建房 → 进房</b>链路（三区服模拟）：三项 2_5 凑成一桌后每个区服拿到同一房号，
 * 三人进同一张跨服桌；断线重连回原座；切主后旧实例回 {@code NOT_OWNER}、新实例接管。
 *
 * <p>三个「游戏服」在用例里是三个回调（各区服收到 match.found 后各自调 room.create 与 room.enter），
 * 不依赖网络与数据库；真实的跨服网关调用由 {@code MatchFlowServiceTest} 与
 * {@code CrossServerRouterGatewayTest} 覆盖。
 */
public class CrossMatchRoomFlowTest {

    private static final int ZONE_A = 11;
    private static final int ZONE_B = 12;
    private static final int ZONE_C = 13;
    private static final long ALICE = 100L;
    private static final long BOB = 101L;
    private static final long CAROL = 102L;
    private static final long EPOCH = 3L;

    private final InMemoryQueue queue = new InMemoryQueue();
    private final RecordingLinks links = new RecordingLinks();
    private final List<String> metrics = new ArrayList<>();
    private final RoomUnit roomUnit = newRoomUnit(EPOCH);

    @org.junit.Before
    public void loadRoomUnit() {
        roomUnit.onLoad();
    }

    @org.junit.BeforeClass
    public static void loadProtocol() throws java.io.IOException {
        // 真实开局会经 DoudizhuHandler 建 DealNotify 等下行消息，必须先装映射与描述符集。
        java.nio.file.Path room = protoRoot("room", "room.proto");
        java.nio.file.Path ddz = protoRoot("doudizhu", "doudizhu.proto");
        com.zyd.game.protobuf.support.ProtobufMappingPool.instance.loadFiles(
                room.resolve("mapping").resolve("room.xml").toString(),
                ddz.resolve("mapping").resolve("doudizhu.xml").toString());
        // 描述符池整体替换：一次载入仓库全部 .ds（含 room_ticket.ds，A5-L 票据消费需要）。
        com.zyd.game.protobuf.support.ProtobufDescriptorPool.instance.loadFiles(protoDir().toString());
    }

    private static java.nio.file.Path protoDir() {
        java.nio.file.Path dir = java.nio.file.Path.of(System.getProperty("user.dir")).toAbsolutePath();
        for (int depth = 0; depth < 6 && dir != null; depth++) {
            for (java.nio.file.Path candidate : List.of(dir.resolve("proto"),
                    dir.resolve("game-platform").resolve("proto"))) {
                if (java.nio.file.Files.isDirectory(candidate)) {
                    return candidate;
                }
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到 proto 目录");
    }

    private static java.nio.file.Path protoRoot(String module, String protoFile) {
        java.nio.file.Path dir = java.nio.file.Path.of(System.getProperty("user.dir")).toAbsolutePath();
        java.nio.file.Path relative = java.nio.file.Path.of("proto", "com", "zyd", "game", "gameserver", "module",
                module);
        java.nio.file.Path underPlatform = java.nio.file.Path.of("game-platform").resolve(relative);
        for (int depth = 0; depth < 6 && dir != null; depth++) {
            for (java.nio.file.Path candidate : List.of(dir.resolve(relative), dir.resolve(underPlatform))) {
                if (java.nio.file.Files.isRegularFile(candidate.resolve(protoFile))) {
                    return candidate;
                }
            }
            dir = dir.getParent();
        }
        throw new AssertionError("找不到 " + module + " 协议目录");
    }

    @Test
    public void threeZonesGetSameRoomIdAndEnterSameTable() {
        List<MatchFoundNotice> notices = new ArrayList<>();
        WarZoneUnit matchUnit = newMatchUnit(new MatchFoundGateway(notices));
        join(matchUnit, ALICE, ZONE_A, 1000);
        join(matchUnit, BOB, ZONE_B, 2000);
        join(matchUnit, CAROL, ZONE_C, 3000);

        assertEquals("凑齐后三人都应收到 match.found", 3, notices.size());
        assertEquals("三次通知是同一桌", 1, notices.stream().map(MatchFoundNotice::matchId).distinct().count());

        // 三台模拟游戏服各自收到通知后以同一 matchId 幂等建房：都必须拿到同一房号。
        Map<Long, String> roomByUser = new LinkedHashMap<>();
        for (MatchFoundNotice notice : notices) {
            for (MatchFoundNotice.Member member : notice.members()) {
                RoomCreateReply created = create(member.userId(), member.zoneId(), notice.matchId());
                assertTrue(created.reason().equals("OK"));
                roomByUser.put(member.userId(), created.roomId());
            }
        }
        assertEquals("三台游戏服必须拿到同一个 roomId", 1, roomByUser.values().stream().distinct().count());
        String roomId2 = roomByUser.get(ALICE);
        assertTrue(roomId2.startsWith("doudizhu-"));

        RoomEnterReply alice = enter(ALICE, ZONE_A, roomId2, EPOCH);
        RoomEnterReply bob = enter(BOB, ZONE_B, roomId2, EPOCH);
        RoomEnterReply carol = enter(CAROL, ZONE_C, roomId2, EPOCH);
        assertTrue(alice.joined());
        assertTrue(bob.joined());
        assertTrue(carol.joined());
        assertEquals(0, alice.seat());
        assertEquals(1, bob.seat());
        assertEquals(2, carol.seat());
        assertEquals(1, roomUnit.manager().roomCount());
        assertTrue("建房指标应可见", metrics.contains("created:doudizhu"));

        // 2_3 准备（经语义化 room.ready 转发）：三人就绪后开局，指标可见。
        RoomCommandReply r1 = ready(ALICE, roomId2);
        RoomCommandReply r2 = ready(BOB, roomId2);
        RoomCommandReply r3 = ready(CAROL, roomId2);
        assertTrue(r1.resultCode(), r1.accepted());
        assertTrue(r2.resultCode(), r2.accepted());
        assertTrue(r3.resultCode(), r3.accepted());
        assertEquals(com.zyd.game.misc.room.core.RoomPhase.PLAYING, roomUnit.manager().room(roomId2).phase());
        assertTrue("开局指标应可见", metrics.contains("started:doudizhu"));

        // room.gameCommand 只透传不透明负载，由 DoudizhuHandler 按 gameCmd 处理。
        RoomCommandReply command = gameCommand(ALICE, roomId2, "3_2", EPOCH);
        assertTrue("已注册游戏处理器必须受理房间传输层命令", command.accepted());
    }

    @Test
    public void staleEpochCommandIsRejectedAsNotOwner() {
        List<MatchFoundNotice> notices = new ArrayList<>();
        WarZoneUnit matchUnit = newMatchUnit(new MatchFoundGateway(notices));
        join(matchUnit, ALICE, ZONE_A, 1000);
        join(matchUnit, BOB, ZONE_B, 2000);
        join(matchUnit, CAROL, ZONE_C, 3000);
        String roomId = create(ALICE, ZONE_A, notices.get(0).matchId()).roomId();
        // 语义化操作里只有带代次的 room.gameCommand 能表达「旧代次路由」。
        RoomCommandReply stale = gameCommand(ALICE, roomId, "3_2", EPOCH - 1);
        assertFalse(stale.accepted());
        assertEquals("NOT_OWNER", stale.resultCode());
        RoomCommandReply unknown = ready(ALICE, "no-such-room");
        assertFalse(unknown.accepted());
        assertEquals("ROOM_NOT_FOUND", unknown.resultCode());
    }

    @Test
    public void reconnectAfterDisconnectKeepsSeat() {
        List<MatchFoundNotice> notices = new ArrayList<>();
        WarZoneUnit matchUnit = newMatchUnit(new MatchFoundGateway(notices));
        join(matchUnit, ALICE, ZONE_A, 1000);
        join(matchUnit, BOB, ZONE_B, 2000);
        join(matchUnit, CAROL, ZONE_C, 3000);
        String roomId = create(ALICE, ZONE_A, notices.get(0).matchId()).roomId();
        enter(ALICE, ZONE_A, roomId, EPOCH);
        enter(BOB, ZONE_B, roomId, EPOCH);
        enter(CAROL, ZONE_C, roomId, EPOCH);
        roomUnit.manager().ready(roomId, ALICE).join();
        roomUnit.manager().ready(roomId, BOB).join();
        assertTrue(roomUnit.manager().ready(roomId, CAROL).join());

        Room room = roomUnit.manager().room(roomId);
        assertFalse("准备齐后必须已经开局", room.isDestroyed());
        room.offline(ALICE);
        RoomEnterReply rejoin = enter(ALICE, ZONE_A, roomId, EPOCH);
        assertTrue(rejoin.joined());
        assertEquals("重连回原座位", 0, rejoin.seat());
    }

    @Test
    public void staleEpochRejectedAndNewOwnerTakesOverAfterFence() {
        List<MatchFoundNotice> notices = new ArrayList<>();
        WarZoneUnit matchUnit = newMatchUnit(new MatchFoundGateway(notices));
        join(matchUnit, ALICE, ZONE_A, 1000);
        join(matchUnit, BOB, ZONE_B, 2000);
        join(matchUnit, CAROL, ZONE_C, 3000);
        String roomId = create(ALICE, ZONE_A, notices.get(0).matchId()).roomId();
        assertTrue(enter(ALICE, ZONE_A, roomId, EPOCH).joined());

        // 旧代次进房：回 NOT_OWNER（调用方据此刷新路由）。
        RoomEnterReply stale = enter(BOB, ZONE_B, roomId, EPOCH - 1);
        assertFalse(stale.joined());
        assertEquals("NOT_OWNER", stale.resultCode());

        // 切主：旧实例被 Fence，拒绝进房且不再推送；新实例（新代次）接管新建的桌。
        links.pushed.clear();
        roomUnit.onFenced();
        RoomEnterReply oldOwner = enter(BOB, ZONE_B, roomId, EPOCH);
        assertFalse(oldOwner.joined());
        assertEquals("NOT_OWNER", oldOwner.resultCode());
        assertTrue(links.pushed.isEmpty() || links.pushed.stream().allMatch(e -> e.equals("dismissed")));

        RoomUnit newOwner = newRoomUnit(EPOCH + 1);
        newOwner.onLoad();
        RoomCreateReply created = newOwner.create(new RoomCreateRequest("r-new", "m-new", "doudizhu", BOB));
        assertTrue(created.created());
        assertTrue(newOwner.enter(new RoomEnterRequest("e-new", BOB, ZONE_B, created.roomId(),
                EPOCH + 1)).joined());
        RoomEnterReply oldEpochOnNew = newOwner.enter(new RoomEnterRequest("e-old", ALICE, ZONE_A,
                created.roomId(), EPOCH));
        assertFalse(oldEpochOnNew.joined());
        assertEquals("NOT_OWNER", oldEpochOnNew.resultCode());
    }

    // ------------------------------------------------------------------ 辅助

    @Test
    public void ticketsIssuedAfterMatchLetEveryMemberEnterAndReplayIsRejected() {
        // A5-L 全链路：匹配凑桌 → 建房 → 游戏服按绑定出票 → 三人凭票进房 → 重放被拒。
        FakeTicketRedis redis = new FakeTicketRedis();
        RoomTicketStore tickets = new RoomTicketStore(redis, () -> 1_700_000_000_000L,
                () -> "nonce-" + java.util.UUID.randomUUID());
        RoomUnit ticketUnit = RoomTestFixtures.unit(TestActorExecutors.actorBacked(),
                (roomId, type) -> links, fact -> { }, ownerId -> new ManualTimers(), new Random(7), EPOCH,
                RoomMetrics.NOOP, tickets, null);
        ticketUnit.onLoad();

        List<MatchFoundNotice> notices = new ArrayList<>();
        WarZoneUnit matchUnit = newMatchUnit(new MatchFoundGateway(notices));
        join(matchUnit, ALICE, ZONE_A, 1000);
        join(matchUnit, BOB, ZONE_B, 2000);
        join(matchUnit, CAROL, ZONE_C, 3000);
        MatchFoundNotice notice = notices.get(0);

        RoomCreateReply created = createOn(ticketUnit, ALICE, ZONE_A, notice.matchId());
        assertTrue(created.created());
        String roomId = created.roomId();

        List<String> nonces = new ArrayList<>();
        List<Integer> seats = new ArrayList<>();
        for (MatchFoundNotice.Member member : notice.members()) {
            RoomTicketStore.Issued issued = tickets.issue(member.userId(), roomId, EPOCH, 120, "");
            nonces.add(issued.ticket().nonce());
            RoomTicketEnterReply reply = enterByTicket(ticketUnit, issued.ticket().nonce(), member.zoneId());
            assertTrue("凭票应能进房：" + member, reply.joined());
            assertEquals("OK", reply.resultCode());
            assertEquals(roomId, reply.roomId());
            assertEquals(EPOCH, reply.leaseEpoch());
            seats.add(reply.seat());
        }
        assertEquals("三张票各占一个不同的座位", 3, new java.util.HashSet<>(seats).size());
        assertTrue(seats.containsAll(List.of(0, 1, 2)));
        assertTrue(ticketUnit.manager().room(roomId).seats().stream().allMatch(s -> s.userId() > 0));

        RoomTicketEnterReply replay = enterByTicket(ticketUnit, nonces.get(0), ZONE_A);
        assertFalse(replay.joined());
        assertEquals("TICKET_REPLAYED", replay.resultCode());
    }

    private WarZoneUnit newMatchUnit(GameServerGateway gateway) {
        WarZoneUnitContext context = new WarZoneUnitContext(MatchCalls.PURPOSE, 1L, 0,
                List.of(ZONE_A, ZONE_B, ZONE_C), 1L, FeatureLifecycleType.PERSISTENT, gateway);
        return new MatchModule(queue).createUnit(context);
    }

    private void join(WarZoneUnit unit, long userId, int zoneId, long at) {
        byte[] payload = new MatchJoinCodec().encodeRequest(new Object[] {
                new MatchJoinRequest("req-" + userId, userId, zoneId, "doudizhu", 0, at)});
        MatchJoinReply reply = (MatchJoinReply) new MatchJoinCodec().decodeReply(
                unit.handle(MatchCalls.OPERATION_JOIN, payload));
        assertTrue(reply.accepted());
    }

    private RoomCreateReply create(long userId, int zoneId, String matchId) {
        return createOn(roomUnit, userId, zoneId, matchId);
    }

    private RoomCreateReply createOn(RoomUnit unit, long userId, int zoneId, String matchId) {
        byte[] payload = new RoomCreateCodec().encodeRequest(new Object[] {
                new RoomCreateRequest("create:" + userId, matchId, "doudizhu", ALICE)});
        return (RoomCreateReply) new RoomCreateCodec().decodeReply(
                unit.handle(RoomCalls.OPERATION_CREATE, payload));
    }

    private RoomTicketEnterReply enterByTicket(RoomUnit unit, String nonce, int zoneId) {
        byte[] payload = new com.zyd.game.rpc.match.RoomTicketEnterCodec().encodeRequest(new Object[] {
                new com.zyd.game.rpc.match.RoomTicketEnterRequest("ticket:" + nonce, nonce, zoneId)});
        return (RoomTicketEnterReply) new com.zyd.game.rpc.match.RoomTicketEnterCodec().decodeReply(
                unit.handle(RoomCalls.OPERATION_ENTER_BY_TICKET, payload));
    }

    /** 只给票据用例用的最小假 Redis（setex / getDel / del）。 */
    private static final class FakeTicketRedis implements com.zyd.game.redis.RedisNode {
        private final Map<String, String> values = new LinkedHashMap<>();

        @Override
        public synchronized String setex(String key, String value, int seconds) {
            values.put(key, value);
            return "OK";
        }

        @Override
        public synchronized String getDel(String key) {
            return values.remove(key);
        }

        @Override
        public synchronized Long del(String key) {
            return values.remove(key) == null ? 0L : 1L;
        }

        @Override public String get(String key) { return values.get(key); }
        @Override public String set(String key, String value) { values.put(key, value); return "OK"; }
        @Override public boolean compareAndSet(String key, String expected, String newValue, int ttlSeconds) {
            throw new UnsupportedOperationException();
        }
        @Override public boolean compareAndDeleteBoth(String primaryKey, String secondaryKey, String expected) {
            throw new UnsupportedOperationException();
        }
        @Override public Long incr(String key) { throw new UnsupportedOperationException(); }
        @Override public Long expire(String key, int seconds) { throw new UnsupportedOperationException(); }
        @Override public String mset(Map<String, String> keyValues) { throw new UnsupportedOperationException(); }
        @Override public void close() { }
    }

    private RoomCommandReply ready(long userId, String roomId) {
        RoomReadyCodec codec = new RoomReadyCodec();
        byte[] payload = codec.encodeRequest(new Object[] {
                new RoomReadyRequest("ready:" + userId, roomId, userId, EPOCH)});
        return (RoomCommandReply) codec.decodeReply(roomUnit.handle(RoomCalls.OPERATION_READY, payload));
    }

    private RoomCommandReply gameCommand(long userId, String roomId, String gameCmd, long leaseEpoch) {
        RoomGameCommandCodec codec = new RoomGameCommandCodec();
        byte[] payload = codec.encodeRequest(new Object[] {
                new RoomGameCommandRequest("cmd:" + userId + ":" + gameCmd, userId, roomId, gameCmd,
                        new byte[0], leaseEpoch)});
        return (RoomCommandReply) codec.decodeReply(
                roomUnit.handle(RoomCalls.OPERATION_GAME_COMMAND, payload));
    }

    private RoomEnterReply enter(long userId, int zoneId, String roomId, long leaseEpoch) {
        byte[] payload = new RoomEnterCodec().encodeRequest(new Object[] {
                new RoomEnterRequest("enter:" + userId, userId, zoneId, roomId, leaseEpoch)});
        return (RoomEnterReply) new RoomEnterCodec().decodeReply(
                roomUnit.handle(RoomCalls.OPERATION_ENTER, payload));
    }

    private RoomUnit newRoomUnit(long epoch) {
        return RoomTestFixtures.unit(TestActorExecutors.actorBacked(), (roomId, type) -> links, fact -> { },
                ownerId -> new ManualTimers(), new Random(7), epoch, new RoomMetrics() {
                    @Override
                    public void roomCreated(String roomType) {
                        metrics.add("created:" + roomType);
                    }

                    @Override
                    public void gameStarted(String roomType) {
                        metrics.add("started:" + roomType);
                    }
                });
    }

    /** 模拟三台游戏服：收到 match.found 后分别记下通知（各自按成员区服取到）。 */
    private static final class MatchFoundGateway implements GameServerGateway {

        private final List<MatchFoundNotice> notices;

        MatchFoundGateway(List<MatchFoundNotice> notices) {
            this.notices = notices;
        }

        @Override
        public void notify(int zoneId, long userId, String event, byte[] payload) {
            if (!MatchCalls.MATCH_FOUND_EVENT.equals(event)) {
                return;
            }
            MatchFoundNotice notice = new MatchFoundCodec().decode(payload);
            // 只有目标玩家所在区服「收到」这条通知。
            assertEquals(userId, notice.members().stream().filter(m -> m.zoneId() == zoneId
                    && m.userId() == userId).findFirst().orElseThrow().userId());
            notices.add(notice);
        }

        @Override
        public void notify(int zoneId, String event, byte[] payload) {
            throw new AssertionError("匹配结果必须带 userId 通知");
        }

        @Override
        public MailDelivery deliverMail(int zoneId, com.zyd.game.rpc.usermail.MailDeliverRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.concurrent.CompletableFuture<byte[]> callUserAction(int zoneId, long userId,
                String commandId, String operation, byte[] payload) {
            return java.util.concurrent.CompletableFuture.failedFuture(new UnsupportedOperationException());
        }
    }

    /** 内存队列（与 MatchUnitTest 同语义的精简版）：按 scope 隔离 + 原子 claim。 */
    private static final class InMemoryQueue implements MatchQueueStore {

        private record Scoped(String scope, MatchIntent intent) {
        }

        private final List<Scoped> intents = new ArrayList<>();

        @Override
        public synchronized void enqueue(String scope, MatchIntent intent) {
            intents.removeIf(existing -> existing.scope.equals(scope)
                    && existing.intent.userId() == intent.userId());
            intents.add(new Scoped(scope, intent));
            intents.sort(Comparator.comparingLong(entry -> entry.intent.enqueuedAtMs()));
        }

        @Override
        public synchronized void cancel(String scope, String roomType, int ratingBucket, long userId) {
            intents.removeIf(existing -> existing.scope.equals(scope) && existing.intent.userId() == userId
                    && existing.intent.roomType().equals(roomType));
        }

        @Override
        public synchronized List<StoredMatchIntent> snapshot(String scope, String roomType, int ratingBucket,
                                                           int limit) {
            List<StoredMatchIntent> out = new ArrayList<>();
            for (Scoped entry : intents) {
                if (out.size() >= limit) {
                    break;
                }
                MatchIntent intent = entry.intent;
                if (entry.scope.equals(scope) && intent.roomType().equals(roomType)
                        && RedisMatchQueueStore.bucket(intent.rating()) == ratingBucket) {
                    out.add(new Stored(intent.userId(), intent.zoneId(), intent.rating(),
                            intent.enqueuedAtMs(), intent.roomType()));
                }
            }
            return out;
        }

        @Override
        public synchronized boolean claim(String scope, String roomType, int ratingBucket,
                                          List<? extends MatchIntent> table) {
            if (table == null || table.isEmpty()) {
                return false;
            }
            for (MatchIntent wanted : table) {
                boolean present = intents.stream().anyMatch(entry -> entry.scope.equals(scope)
                        && entry.intent.roomType().equals(roomType)
                        && RedisMatchQueueStore.bucket(entry.intent.rating()) == ratingBucket
                        && entry.intent.userId() == wanted.userId());
                if (!present) {
                    return false;
                }
            }
            intents.removeIf(entry -> entry.scope.equals(scope)
                    && entry.intent.roomType().equals(roomType)
                    && RedisMatchQueueStore.bucket(entry.intent.rating()) == ratingBucket
                    && table.stream().anyMatch(wanted -> wanted.userId() == entry.intent.userId()));
            return true;
        }

        private record Stored(long userId, int zoneId, int rating, long enqueuedAtMs, String roomType)
                implements StoredMatchIntent {
        }
    }

    private static final class ManualTimers implements TimerScheduler {
        @Override
        public TimerHandle scheduleOnce(long delayMillis, Runnable task) {
            return () -> { };
        }
    }

    /** 记录房间推送（只记事件名，不建协议消息）。 */
    private static final class RecordingLinks implements RoomLinks {

        final List<String> pushed = new ArrayList<>();

        @Override
        public void send(long userId, String cmd, Object msg) {
            pushed.add(userId + ":" + cmd);
        }

        @Override
        public void broadcast(String cmd, Object msg) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void publishState(Room room) {
            pushed.add("state");
        }

        @Override
        public void publishSettlement(Room room, SettlementOutcome outcome) {
            pushed.add("settlement");
        }

        @Override
        public void publishDismissed(Room room, String reason) {
            pushed.add("dismissed");
        }

        @Override
        public void publishError(long userId, int resultConst, String message) {
            pushed.add(userId + ":error");
        }
    }
}
