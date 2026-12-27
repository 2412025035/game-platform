package com.zyd.game.crossserver.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;

import com.zyd.game.crossserver.CrossServerMetrics;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.RoomLinks;
import com.zyd.game.misc.room.core.RoomMetrics;
import com.zyd.game.misc.room.core.SettlementOutcome;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomEnterReply;
import com.zyd.game.rpc.match.RoomEnterRequest;
import com.zyd.game.rpc.match.RoomTicketEnterCodec;
import com.zyd.game.rpc.match.RoomTicketEnterReply;
import com.zyd.game.rpc.match.RoomTicketEnterRequest;
import com.zyd.game.rpc.ticket.RoomTicketRedis;
import com.zyd.game.rpc.ticket.RoomTicketStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * A5-L：{@code room.enterByTicket} 消费一次性票据进房（GETDEL 防重放），以及票据被消费后的各类拒绝语义。
 *
 * <p>用同步执行器 + 记录型出口 + 内存假 Redis：断言不依赖分片 actor、网络或真实 Redis。
 * 路径 A（{@code room.enter} 只校验 {@code leaseEpoch}）的既有用例在 {@link DdzRoomUnitTest}。
 */
public class DdzRoomTicketTest {

    private static final long OWNER = 100L;

    @org.junit.BeforeClass
    public static void loadDescriptors() {
        // 票据按 room_ticket.proto 描述符动态编解码；描述符池整体替换，一次载入仓库全部 .ds。
        java.nio.file.Path dir = java.nio.file.Path.of(System.getProperty("user.dir")).toAbsolutePath();
        java.nio.file.Path proto = null;
        for (int depth = 0; depth < 6 && dir != null; depth++) {
            for (java.nio.file.Path candidate : java.util.List.of(dir.resolve("proto"),
                    dir.resolve("game-platform").resolve("proto"))) {
                if (java.nio.file.Files.isDirectory(candidate)) {
                    proto = candidate;
                    break;
                }
            }
            if (proto != null) {
                break;
            }
            dir = dir.getParent();
        }
        org.junit.Assert.assertNotNull("找不到 proto 目录", proto);
        com.zyd.game.protobuf.support.ProtobufDescriptorPool.instance.loadFiles(proto.toString());
        org.junit.Assert.assertNotNull("room_ticket.ds 必须已生成",
                com.zyd.game.protobuf.support.ProtobufDescriptorPool.instance
                        .getDescriptor("com.zyd.game.crossserver.ticket.RoomTicket"));
    }

    private final AtomicLong now = new AtomicLong(1_700_000_000_000L);

    private final FakeRedis redis = new FakeRedis();

    private final AtomicInteger nonceSeq = new AtomicInteger();

    private final RoomTicketStore store = new RoomTicketStore(redis, now::get,
            () -> String.format("nonce-%08d", nonceSeq.incrementAndGet()));

    private final List<String> pushed = new ArrayList<>();

    private DdzRoomUnit newUnit(long epoch, RoomTicketStore ticketStore, CrossServerMetrics metrics) {
        return new DdzRoomUnit(TestActorExecutors.actorBacked(),
                (roomId, type) -> recordingLinks(), fact -> { }, ownerId -> new DdzRoomUnitTest.ManualTimers(),
                new Random(7), epoch, metrics == null ? RoomMetrics.NOOP : metrics, ticketStore, metrics);
    }

    private String roomWithTicketStore(DdzRoomUnit unit) {
        unit.onLoad();
        return unit.createRoom(OWNER);
    }

    private RoomTicketEnterReply enterByTicket(DdzRoomUnit unit, String nonce, int zoneId) {
        byte[] payload = new RoomTicketEnterCodec().encodeRequest(new Object[] {
                new RoomTicketEnterRequest("req:" + nonce, nonce, zoneId)});
        byte[] reply = unit.handle(RoomCalls.OPERATION_ENTER_BY_TICKET, payload);
        return (RoomTicketEnterReply) new RoomTicketEnterCodec().decodeReply(reply);
    }

    @Test
    public void validTicketIsConsumedAndSeatsPlayer() {
        DdzRoomUnit unit = newUnit(7L, store, null);
        String roomId = roomWithTicketStore(unit);
        RoomTicketStore.Issued issued = store.issue(OWNER, roomId, 7L, 60, "");

        RoomTicketEnterReply reply = enterByTicket(unit, issued.ticket().nonce(), 11);

        assertTrue(reply.joined());
        assertEquals(0, reply.seat());
        assertEquals("OK", reply.resultCode());
        assertEquals(roomId, reply.roomId());
        assertEquals(7L, reply.leaseEpoch());
        assertEquals("进房记录来源区服供推送寻址", Integer.valueOf(11), unit.zoneOfUser().get(OWNER));
        assertFalse("GETDEL 已把票取走", redis.values.containsKey(issued.ticket().key()));
    }

    @Test
    public void replayOfConsumedTicketIsRejected() {
        DdzRoomUnit unit = newUnit(7L, store, null);
        String roomId = roomWithTicketStore(unit);
        RoomTicketStore.Issued issued = store.issue(OWNER, roomId, 7L, 60, "");
        assertTrue(enterByTicket(unit, issued.ticket().nonce(), 11).joined());

        RoomTicketEnterReply replay = enterByTicket(unit, issued.ticket().nonce(), 11);

        assertFalse(replay.joined());
        assertEquals(-1, replay.seat());
        assertEquals("TICKET_REPLAYED", replay.resultCode());
        assertEquals("失败应答不暴露房号", "", replay.roomId());
    }

    @Test
    public void expiredTicketIsRejected() {
        DdzRoomUnit unit = newUnit(7L, store, null);
        String roomId = roomWithTicketStore(unit);
        RoomTicketStore.Issued issued = store.issue(OWNER, roomId, 7L, 60, "");
        now.addAndGet(60_001L);

        RoomTicketEnterReply reply = enterByTicket(unit, issued.ticket().nonce(), 11);

        assertFalse(reply.joined());
        assertEquals("TICKET_EXPIRED", reply.resultCode());
    }

    @Test
    public void blankAndUnknownNonceAreRejectedWithDistinctCodes() {
        DdzRoomUnit unit = newUnit(7L, store, null);
        roomWithTicketStore(unit);

        assertEquals("TICKET_INVALID", enterByTicket(unit, "  ", 11).resultCode());
        assertEquals("未知 nonce 在 GETDEL 下与重放同口径", "TICKET_REPLAYED",
                enterByTicket(unit, "nonce-does-not-exist", 11).resultCode());
    }

    @Test
    public void missingTicketStoreRejectsWithoutConsumingAnything() {
        // 未配置票据 Redis：路径 A 可用，带票请求明确回 TICKET_UNAVAILABLE（不能假装成功）。
        DdzRoomUnit unit = newUnit(7L, null, null);
        unit.onLoad();
        String roomId = unit.createRoom(OWNER);
        RoomTicketStore.Issued issued = store.issue(OWNER, roomId, 7L, 60, "");

        RoomTicketEnterReply reply = enterByTicket(unit, issued.ticket().nonce(), 11);

        assertFalse(reply.joined());
        assertEquals("TICKET_UNAVAILABLE", reply.resultCode());
        assertTrue("没有 store 时不应碰 Redis，票仍在", redis.values.containsKey(issued.ticket().key()));
    }

    @Test
    public void redisFailureIsUnavailableNotReplayed() {
        DdzRoomUnit unit = newUnit(7L, store, null);
        String roomId = roomWithTicketStore(unit);
        RoomTicketStore.Issued issued = store.issue(OWNER, roomId, 7L, 60, "");
        redis.failGetDel = true;

        RoomTicketEnterReply reply = enterByTicket(unit, issued.ticket().nonce(), 11);

        assertFalse(reply.joined());
        assertEquals("Redis 不可达是部署故障，不能折成重放", "TICKET_UNAVAILABLE", reply.resultCode());
    }

    @Test
    public void staleEpochTicketIsRejectedAsNotOwnerAndBurned() {
        DdzRoomUnit unit = newUnit(8L, store, null);
        String roomId = roomWithTicketStore(unit);
        RoomTicketStore.Issued issued = store.issue(OWNER, roomId, 7L, 60, "");

        RoomTicketEnterReply reply = enterByTicket(unit, issued.ticket().nonce(), 11);

        assertFalse(reply.joined());
        assertEquals("NOT_OWNER", reply.resultCode());
        assertEquals(roomId, reply.roomId());
        assertEquals("票据带的是旧代次", 7L, reply.leaseEpoch());
        RoomTicketStore.Consumption again = store.consume(issued.ticket().nonce());
        assertFalse("旧票已被消费作废，需游戏服重签", again.accepted());
        assertEquals(com.zyd.game.rpc.ticket.TicketRejectReason.REPLAYED, again.rejectReason());
        RoomEnterReply pathA = unit.enter(new RoomEnterRequest("e1", OWNER, 11, roomId, "doudizhu", 8L));
        assertTrue("被拒的票据没有占座，路径 A 仍可正常进房", pathA.joined());
    }

    @Test
    public void ticketForMissingRoomIsRejected() {
        DdzRoomUnit unit = newUnit(7L, store, null);
        unit.onLoad();
        RoomTicketStore.Issued issued = store.issue(OWNER, "missing-room", 7L, 60, "");

        RoomTicketEnterReply reply = enterByTicket(unit, issued.ticket().nonce(), 11);

        assertFalse(reply.joined());
        assertEquals("ROOM_NOT_FOUND", reply.resultCode());
        assertEquals("missing-room", reply.roomId());
    }

    @Test
    public void fencedUnitRejectsBeforeConsumingTicket() {
        DdzRoomUnit unit = newUnit(7L, store, null);
        String roomId = roomWithTicketStore(unit);
        RoomTicketStore.Issued issued = store.issue(OWNER, roomId, 7L, 60, "");
        unit.onFenced();

        RoomTicketEnterReply reply = enterByTicket(unit, issued.ticket().nonce(), 11);

        assertFalse(reply.joined());
        assertEquals("NOT_OWNER", reply.resultCode());
        assertTrue("被 Fence 的单元不应烧掉玩家的票", redis.values.containsKey(issued.ticket().key()));
    }

    @Test
    public void ticketOutcomesAreCountedInMetrics() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CrossServerMetrics metrics = new CrossServerMetrics(registry, null);
        DdzRoomUnit unit = newUnit(7L, store, metrics);
        String roomId = roomWithTicketStore(unit);
        RoomTicketStore.Issued issued = store.issue(OWNER, roomId, 7L, 60, "");

        assertTrue(enterByTicket(unit, issued.ticket().nonce(), 11).joined());
        assertEquals("TICKET_REPLAYED", enterByTicket(unit, issued.ticket().nonce(), 11).resultCode());

        assertEquals(1.0, registry.get("crossserver.ticket.consumed").tag("result", "ok")
                .counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.ticket.consumed").tag("result", "replayed")
                .counter().count(), 0.0);
    }

    @Test
    public void ticketRedisHelperFallsBackToNullWhenUnconfigured() {
        System.clearProperty(RoomTicketRedis.PROP_HOST);
        System.clearProperty(RoomTicketRedis.PROP_PORT);
        System.clearProperty(RoomTicketRedis.PROP_DB);
        org.junit.Assert.assertNull(RoomTicketRedis.openIfConfigured());
    }

    private RoomLinks recordingLinks() {
        return new RoomLinks() {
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
        };
    }

    /** 内存假 Redis：getDel 原子（synchronized），可注入失败。 */
    private static final class FakeRedis implements com.zyd.game.redis.RedisNode {
        final Map<String, String> values = new HashMap<>();
        final Map<String, Integer> ttls = new HashMap<>();
        boolean failGetDel;

        @Override
        public synchronized String setex(String key, String value, int seconds) {
            values.put(key, value);
            ttls.put(key, seconds);
            return "OK";
        }

        @Override
        public synchronized String getDel(String key) {
            if (failGetDel) {
                throw new IllegalStateException("redis down");
            }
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
}
