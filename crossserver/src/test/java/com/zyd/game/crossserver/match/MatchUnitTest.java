package com.zyd.game.crossserver.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.zyd.game.misc.match.MatchIntent;
import com.zyd.game.misc.match.MatchQueueStore;
import com.zyd.game.misc.match.RedisMatchQueueStore;
import com.zyd.game.misc.match.StoredMatchIntent;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.rpc.match.MatchCalls;
import com.zyd.game.rpc.match.MatchFoundCodec;
import com.zyd.game.rpc.match.MatchFoundNotice;
import com.zyd.game.rpc.match.MatchCancelReply;
import com.zyd.game.rpc.match.MatchCancelRequest;
import com.zyd.game.rpc.match.MatchJoinCodec;
import com.zyd.game.rpc.match.MatchJoinReply;
import com.zyd.game.rpc.match.MatchJoinRequest;

/**
 * {@link MatchUnit} 的匹配裁决：入队、凑 3 人、位置、取消幂等、无存储时拒绝。
 *
 * <p>用内存队列替身（{@link InMemoryQueue}）而不起 Redis：被测的是「裁决 + 出队」，
 * 队列本身的 ZSET 语义由 {@code misc} 的 {@code RedisMatchQueueStoreTest} 覆盖。
 */
public class MatchUnitTest {

    private static final String ROOM = "doudizhu";
    private static final Map<String, RoomType> ROOM_TYPES = Map.of(ROOM,
            new RoomType(ROOM, "test", 3, 3, 0, Map.of()));

    private static MatchUnit unit(MatchQueueStore store, List<Integer> zones,
                                  com.zyd.game.crossserver.GameServerGateway gateway) {
        return new MatchUnit(store, ROOM_TYPES, zones, gateway, "", null, System::currentTimeMillis);
    }

    private static MatchUnit unit(MatchQueueStore store, List<Integer> zones,
                                  com.zyd.game.crossserver.GameServerGateway gateway,
                                  String scope, com.zyd.game.crossserver.CrossServerMetrics metrics) {
        return new MatchUnit(store, ROOM_TYPES, zones, gateway, scope, metrics, System::currentTimeMillis);
    }

    private static MatchUnit unit(MatchQueueStore store, List<Integer> zones,
                                  com.zyd.game.crossserver.GameServerGateway gateway, String scope,
                                  com.zyd.game.crossserver.CrossServerMetrics metrics,
                                  java.util.function.LongSupplier clock) {
        return new MatchUnit(store, ROOM_TYPES, zones, gateway, scope, metrics, clock);
    }

    private final InMemoryQueue queue = new InMemoryQueue();

    private final MatchUnit unit = MatchUnit.forTest(queue, ROOM_TYPES);

    private static MatchJoinRequest join(long userId, int rating, long at) {
        return new MatchJoinRequest("req-" + userId, userId, 1, ROOM, rating, at);
    }

    @Test
    public void firstPlayerWaitsAtPositionOne() {
        MatchJoinReply reply = unit.join(join(1L, 0, 1000));
        assertTrue(reply.accepted());
        assertEquals(1, reply.position());
        assertEquals("OK", reply.reason());
    }

    @Test
    public void secondPlayerWaitsAtPositionTwo() {
        unit.join(join(1L, 0, 1000));
        MatchJoinReply reply = unit.join(join(2L, 0, 2000));
        assertTrue(reply.accepted());
        assertEquals(2, reply.position());
    }

    @Test
    public void thirdPlayerCompletesTableAndQueueIsEmptied() {
        unit.join(join(1L, 0, 1000));
        unit.join(join(2L, 0, 2000));
        MatchJoinReply reply = unit.join(join(3L, 0, 3000));
        assertTrue(reply.accepted());
        assertEquals(0, reply.position()); // 已入桌
        assertEquals(0, queue.size());      // 一桌被整体移除
    }

    @Test
    public void ratingOutsideWindowDoesNotCompleteTable() {
        unit.join(join(1L, 0, 1000));
        unit.join(join(2L, 0, 2000));
        // 第 3 人与前两人评分跨度超过默认窗口：不凑桌，继续排队。
        MatchJoinReply reply = unit.join(join(3L, 1000, 3000));
        assertTrue(reply.accepted());
        assertTrue(reply.position() > 0); // 仍在排队，没入桌
        assertEquals(3, queue.size());
    }

    @Test
    public void cancelIsIdempotent() {
        unit.join(join(7L, 0, 1000));
        MatchCancelReply first = unit.cancel(new MatchCancelRequest("c-1", 7L, ROOM,
                RedisMatchQueueStore.bucket(0)));
        MatchCancelReply second = unit.cancel(new MatchCancelRequest("c-2", 7L, ROOM,
                RedisMatchQueueStore.bucket(0)));
        assertTrue(first.cancelled());
        assertTrue(second.cancelled()); // 幂等：不在队列里也回成功
        assertEquals(0, queue.size());
    }

    @Test
    public void missingStoreRejectsJoinInsteadOfPretending() {
        MatchUnit noStore = MatchUnit.forTest(null, ROOM_TYPES);
        MatchJoinReply reply = noStore.join(join(1L, 0, 1000));
        assertFalse(reply.accepted());
        assertEquals(MatchUnit.REASON_STORE_UNAVAILABLE, reply.reason());
    }

    @Test
    public void missingStoreRejectsCancel() {
        MatchUnit noStore = MatchUnit.forTest(null, ROOM_TYPES);
        MatchCancelReply reply = noStore.cancel(new MatchCancelRequest("c", 1L, ROOM, 0));
        assertFalse(reply.cancelled());
        assertEquals(MatchUnit.REASON_STORE_UNAVAILABLE, reply.reason());
    }

    @Test
    public void invalidUserIsRejected() {
        MatchJoinReply reply = unit.join(join(0L, 0, 1000));
        assertFalse(reply.accepted());
        assertEquals(MatchUnit.REASON_INVALID, reply.reason());
    }

    @Test
    public void unregisteredRoomTypeIsRejectedAndSeatsComeFromRegisteredRoomType() {
        InMemoryQueue queue = new InMemoryQueue();
        RoomType twoSeats = new RoomType("two-seat", "test", 2, 2, 0, Map.of());
        MatchUnit dynamic = MatchUnit.forTest(queue, Map.of(ROOM, ROOM_TYPES.get(ROOM), "two-seat", twoSeats));

        MatchJoinReply missing = dynamic.join(new MatchJoinRequest("missing", 1L, 1, "missing", 0, 1000));
        assertFalse("未注册房型必须拒绝", missing.accepted());
        assertEquals(MatchUnit.REASON_INVALID, missing.reason());

        assertTrue(dynamic.join(new MatchJoinRequest("a", 10L, 1, "two-seat", 0, 1000)).accepted());
        MatchJoinReply paired = dynamic.join(new MatchJoinRequest("b", 11L, 1, "two-seat", 0, 2000));
        assertTrue(paired.accepted());
        assertEquals("2 座房型第二人即开局", 0, paired.position());
        assertEquals(0, queue.size());

        dynamic.join(new MatchJoinRequest("c", 20L, 1, ROOM, 0, 3000));
        MatchJoinReply stillWaiting = dynamic.join(new MatchJoinRequest("d", 21L, 1, ROOM, 0, 4000));
        assertEquals("3 座房型第二人仍需等待", 2, stillWaiting.position());
        MatchJoinReply third = dynamic.join(new MatchJoinRequest("e", 22L, 1, ROOM, 0, 5000));
        assertEquals(0, third.position());
    }

    @Test
    public void handleDispatchesJoinOperation() {
        byte[] payload = new MatchJoinCodec().encodeRequest(new Object[] {join(1L, 0, 1000)});
        byte[] reply = unit.handle(MatchCalls.OPERATION_JOIN, payload);
        MatchJoinReply decoded = (MatchJoinReply) new MatchJoinCodec().decodeReply(reply);
        assertTrue(decoded.accepted());
    }

    @Test
    public void handleRejectsUnknownOperation() {
        try {
            unit.handle("match.unknown", new byte[0]);
            org.junit.Assert.fail("未知操作应抛异常");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("match.unknown"));
        }
    }

    @Test
    public void completionFansOutMatchFoundToEveryMemberZone() {
        RecordingGateway gateway = new RecordingGateway();
        MatchUnit grouped = unit(queue, List.of(11, 12, 13), gateway);
        grouped.join(new MatchJoinRequest("r1", 100L, 11, ROOM, 0, 1000));
        grouped.join(new MatchJoinRequest("r2", 101L, 12, ROOM, 0, 2000));
        MatchJoinReply third = grouped.join(new MatchJoinRequest("r3", 102L, 13, ROOM, 0, 3000));
        assertTrue(third.accepted());
        assertEquals(0, third.position());
        assertEquals("三个成员所在区服都要收到 match.found", 3, gateway.events.size());
        assertEquals(List.of(11, 12, 13), gateway.events.stream().map(e -> e.zoneId).toList());
        assertEquals(List.of(100L, 101L, 102L), gateway.events.stream().map(e -> e.userId).toList());
        assertEquals(1, gateway.events.stream().map(e -> e.payload).distinct().count());
        MatchFoundNotice notice = new MatchFoundCodec().decode(gateway.events.get(0).payload);
        assertTrue(notice.matchId().startsWith("m-"));
        assertEquals(ROOM, notice.roomType());
        assertEquals(MatchCalls.LINK_MODE_GATEWAY, notice.linkMode());
        assertEquals(List.of(new MatchFoundNotice.Member(100L, 11), new MatchFoundNotice.Member(101L, 12),
                new MatchFoundNotice.Member(102L, 13)), notice.members());
    }

    @Test
    public void onlyPlayersFromOwnGroupAreMatchedTogether() {
        RecordingGateway gateway = new RecordingGateway();
        MatchUnit grouped = unit(queue, List.of(11, 12, 13), gateway);
        grouped.join(new MatchJoinRequest("r1", 100L, 11, ROOM, 0, 1000));
        MatchJoinReply foreign = grouped.join(new MatchJoinRequest("r2", 999L, 99, ROOM, 0, 1500));
        assertTrue("别的组不能与本组凑桌", foreign.position() > 0);
        assertTrue(gateway.events.isEmpty());
        grouped.join(new MatchJoinRequest("r3", 101L, 12, ROOM, 0, 2000));
        assertEquals("第三人不在本组：仍不凑桌", 0, gateway.events.size());
        grouped.join(new MatchJoinRequest("r4", 102L, 13, ROOM, 0, 3000));
        assertEquals(List.of(100L, 101L, 102L), gateway.events.stream().map(e -> e.userId).toList());
        assertEquals("外组玩家仍留在队列里等自己的组", 1, queue.size());
    }

    @Test
    public void queueSurvivesMatcherRestart() {
        // 模拟匹配器进程重启：队列在共享存储里，新单元接手后第三人照样能凑齐这桌。
        InMemoryQueue shared = new InMemoryQueue();
        unit(shared, List.of(11, 12, 13), new RecordingGateway())
                .join(new MatchJoinRequest("r1", 100L, 11, ROOM, 0, 1000));
        unit(shared, List.of(11, 12, 13), new RecordingGateway())
                .join(new MatchJoinRequest("r2", 101L, 12, ROOM, 0, 2000));
        RecordingGateway restarted = new RecordingGateway();
        MatchUnit afterRestart = unit(shared, List.of(11, 12, 13), restarted);
        MatchJoinReply third = afterRestart.join(new MatchJoinRequest("r3", 102L, 13, ROOM, 0, 3000));
        assertEquals(0, third.position());
        assertEquals("重启后新单元必须接着把整个桌成员都通知到", 3, restarted.events.size());
        assertEquals(0, shared.size());
    }

    @Test
    public void scopeIsolatesGroupsSharingSameStore() {
        InMemoryQueue shared = new InMemoryQueue();
        RecordingGateway g0Gateway = new RecordingGateway();
        RecordingGateway g1Gateway = new RecordingGateway();
        MatchUnit g0 = unit(shared, List.of(11, 12, 13), g0Gateway, "g0", null);
        MatchUnit g1 = unit(shared, List.of(21, 22, 23), g1Gateway, "g1", null);

        g0.join(new MatchJoinRequest("a1", 100L, 11, ROOM, 0, 1000));
        g0.join(new MatchJoinRequest("a2", 101L, 12, ROOM, 0, 2000));
        g1.join(new MatchJoinRequest("b1", 200L, 21, ROOM, 0, 1500));
        g1.join(new MatchJoinRequest("b2", 201L, 22, ROOM, 0, 2500));

        MatchJoinReply a3 = g0.join(new MatchJoinRequest("a3", 102L, 13, ROOM, 0, 3000));
        assertEquals(0, a3.position());
        assertEquals("g0 凑齐 3 人", 3, g0Gateway.events.size());
        assertTrue("g1 还没凑齐，不能收到 fanout", g1Gateway.events.isEmpty());
        assertEquals("g1 的 2 人仍在各自队列", 2, shared.size());
        MatchJoinReply b3 = g1.join(new MatchJoinRequest("b3", 202L, 23, ROOM, 0, 4000));
        assertEquals(0, b3.position());
        assertEquals(3, g1Gateway.events.size());
        assertEquals(0, shared.size());
    }

    @Test
    public void claimConflictRetriesAndDoesNotFanoutTwice() {
        InMemoryQueue backing = new InMemoryQueue();
        FlakyClaimQueue store = new FlakyClaimQueue(backing);
        RecordingGateway gateway = new RecordingGateway();
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        com.zyd.game.crossserver.CrossServerMetrics metrics =
                new com.zyd.game.crossserver.CrossServerMetrics(registry, null);
        MatchUnit unit = unit(store, List.of(11, 12, 13), gateway, "g0", metrics);

        unit.join(new MatchJoinRequest("r1", 100L, 11, ROOM, 0, 1000));
        unit.join(new MatchJoinRequest("r2", 101L, 12, ROOM, 0, 2000));
        store.stealFirstMemberOnNextClaim = 100L; // 模拟另一匹配器抢先领走了 userId=100
        MatchJoinReply reply = unit.join(new MatchJoinRequest("r3", 102L, 13, ROOM, 0, 3000));

        assertTrue(reply.accepted());
        assertTrue("剩 2 人凑不齐，第三人继续排队", reply.position() > 0);
        assertTrue("输家不能 fanout", gateway.events.isEmpty());
        assertEquals("冲突后必须重试", 1.0,
                registry.get("crossserver.match.claim.conflict").counter().count(), 0.0);
        assertEquals("被抢先的成员已离队，剩 2 人仍在排队", 2, backing.size());
        assertTrue("重取快照后重新算排名", reply.position() >= 1);
    }

    @Test
    public void claimConflictWhereWinnerTakesRequesterReturnsMatchedWithoutRequeue() {
        InMemoryQueue backing = new InMemoryQueue();
        FlakyClaimQueue store = new FlakyClaimQueue(backing);
        RecordingGateway gateway = new RecordingGateway();
        MatchUnit unit = unit(store, List.of(11, 12, 13), gateway, "g0", null);

        unit.join(new MatchJoinRequest("r1", 100L, 11, ROOM, 0, 1000));
        unit.join(new MatchJoinRequest("r2", 101L, 12, ROOM, 0, 2000));
        store.stealAllOnNextClaim = true; // 别的匹配器把整桌（含本人）领走并 fanout
        MatchJoinReply reply = unit.join(new MatchJoinRequest("r3", 102L, 13, ROOM, 0, 3000));

        assertEquals("被胜者那桌带走：回已入桌", 0, reply.position());
        assertEquals("不能重新入队造成二次匹配", 0, backing.size());
        assertEquals("fanout 由胜者负责，本方不能再发", 0, gateway.events.size());
    }

    @Test
    public void metricsRecordJoinResultsAndWaitWhenMatched() {
        InMemoryQueue queue = new InMemoryQueue();
        RecordingGateway gateway = new RecordingGateway();
        io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        com.zyd.game.crossserver.CrossServerMetrics metrics =
                new com.zyd.game.crossserver.CrossServerMetrics(registry, null);
        MatchUnit unit = unit(queue, List.of(11, 12, 13), gateway, "g0", metrics,
                () -> 5_000L);

        unit.join(new MatchJoinRequest("r1", 100L, 11, ROOM, 0, 1000));
        unit.join(new MatchJoinRequest("r2", 101L, 12, ROOM, 0, 2000));
        unit.join(new MatchJoinRequest("r3", 102L, 13, ROOM, 0, 3000));

        assertEquals(1.0, registry.get("crossserver.match.table").counter().count(), 0.0);
        assertEquals(1.0, registry.get("crossserver.match.join").tag("result", "matched").counter().count(), 0.0);
        assertEquals(2.0, registry.get("crossserver.match.join").tag("result", "queued").counter().count(), 0.0);
        io.micrometer.core.instrument.Timer wait = registry.get("crossserver.match.wait")
                .tag("roomType", ROOM).timer();
        assertEquals(3L, wait.count());
        assertEquals(9_000.0, wait.totalTime(java.util.concurrent.TimeUnit.MILLISECONDS), 0.5);
    }

    /** 记录通道 C（带 userId）的通知。 */
    private static final class RecordingGateway implements com.zyd.game.crossserver.GameServerGateway {

        record Event(int zoneId, long userId, String event, byte[] payload) {
        }

        final List<Event> events = new ArrayList<>();

        @Override
        public void notify(int zoneId, long userId, String event, byte[] payload) {
            events.add(new Event(zoneId, userId, event, payload));
        }

        @Override
        public void notify(int zoneId, String event, byte[] payload) {
            throw new AssertionError("匹配结果必须带 userId 通知（对端按 crossserver.userId 找会话）");
        }

        @Override
        public com.zyd.game.crossserver.MailDelivery deliverMail(int zoneId,
                com.zyd.game.rpc.usermail.MailDeliverRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public java.util.concurrent.CompletableFuture<byte[]> callUserAction(int zoneId, long userId,
                String commandId, String operation, byte[] payload) {
            return java.util.concurrent.CompletableFuture.failedFuture(new UnsupportedOperationException());
        }
    }

    /** 内存队列：按入队时间排序，语义与 ZSET 实现一致（足够测裁决）。支持按 scope 隔离与原子 claim。 */
    private static final class InMemoryQueue implements MatchQueueStore {

        private final List<Scoped> intents = new ArrayList<>();

        private record Scoped(String scope, MatchIntent intent) {
        }

        @Override
        public synchronized void enqueue(String scope, MatchIntent intent) {
            intents.removeIf(existing -> existing.scope.equals(scope)
                    && existing.intent.userId() == intent.userId());
            intents.add(new Scoped(scope, intent));
            intents.sort(java.util.Comparator.comparingLong(entry -> entry.intent.enqueuedAtMs()));
        }

        @Override
        public synchronized void cancel(String scope, String roomType, int ratingBucket, long userId) {
            intents.removeIf(existing -> existing.scope.equals(scope)
                    && existing.intent.userId() == userId
                    && existing.intent.roomType().equals(roomType)
                    && RedisMatchQueueStore.bucket(existing.intent.rating()) == ratingBucket);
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

        int size() {
            return intents.size();
        }

        synchronized void removeUser(long userId) {
            intents.removeIf(entry -> entry.intent.userId() == userId);
        }

        synchronized void clear() {
            intents.clear();
        }

        private record Stored(long userId, int zoneId, int rating, long enqueuedAtMs, String roomType)
                implements StoredMatchIntent {
        }
    }

    /** 在 claim 上注入「被别的裁决者抢先」的队列包装（确定性复现多匹配器竞争）。 */
    private static final class FlakyClaimQueue implements MatchQueueStore {

        private final InMemoryQueue delegate;

        long stealFirstMemberOnNextClaim = -1L;

        boolean stealAllOnNextClaim;

        int claimCalls;

        FlakyClaimQueue(InMemoryQueue delegate) {
            this.delegate = delegate;
        }

        @Override
        public void enqueue(String scope, MatchIntent intent) {
            delegate.enqueue(scope, intent);
        }

        @Override
        public void cancel(String scope, String roomType, int ratingBucket, long userId) {
            delegate.cancel(scope, roomType, ratingBucket, userId);
        }

        @Override
        public List<StoredMatchIntent> snapshot(String scope, String roomType, int ratingBucket, int limit) {
            return delegate.snapshot(scope, roomType, ratingBucket, limit);
        }

        @Override
        public boolean claim(String scope, String roomType, int ratingBucket, List<? extends MatchIntent> table) {
            claimCalls++;
            if (stealFirstMemberOnNextClaim > 0) {
                long victim = stealFirstMemberOnNextClaim;
                stealFirstMemberOnNextClaim = -1L;
                delegate.removeUser(victim);
                return false;
            }
            if (stealAllOnNextClaim) {
                stealAllOnNextClaim = false;
                delegate.clear();
                return false;
            }
            return delegate.claim(scope, roomType, ratingBucket, table);
        }
    }
}
