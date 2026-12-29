package com.zyd.game.crossserver.room;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.Test;

import com.zyd.game.misc.room.core.JoinResult;
import com.zyd.game.misc.room.core.Room;
import com.zyd.game.misc.room.core.RoomLinks;
import com.zyd.game.misc.room.core.RoomMetrics;
import com.zyd.game.misc.room.core.SettlementOutcome;
import com.zyd.game.misc.room.core.TimerScheduler;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.rpc.match.RoomCalls;
import com.zyd.game.rpc.match.RoomCreateCodec;
import com.zyd.game.rpc.match.RoomCreateReply;
import com.zyd.game.rpc.match.RoomCreateRequest;
import com.zyd.game.rpc.match.RoomEnterCodec;
import com.zyd.game.rpc.match.RoomEnterReply;
import com.zyd.game.rpc.match.RoomEnterRequest;
import com.zyd.game.rpc.match.RoomLeaveCodec;
import com.zyd.game.rpc.match.RoomLeaveRequest;
import com.zyd.game.rpc.match.RoomNextRoundCodec;
import com.zyd.game.rpc.match.RoomNextRoundRequest;
import com.zyd.game.rpc.match.RoomReadyCodec;
import com.zyd.game.rpc.match.RoomReadyRequest;
import com.zyd.game.rpc.match.RoomCommandReply;

/**
 * {@link RoomUnit} 的承载：进房、座位、重连、失联停服与命令往返。
 *
 * <p>房间任务走真实分片 Actor（{@link TestActorExecutors}），记录型出口代替真实回源：
 * 断言「进房结果与推送事件」，并验证与生产一致的 Actor 串行语义；不依赖网络或协议描述符池。
 */
public class RoomUnitTest {

    private final List<String> pushed = new ArrayList<>();

    private final RoomUnit unit = RoomTestFixtures.unit(
            TestActorExecutors.actorBacked(), (roomId, type) -> recordingLinks(), fact -> { },
            ownerId -> new ManualTimers(), new Random(1));

    @Test
    public void enterSeatsPlayerAndRepliesSeat() {
        unit.onLoad();
        String roomId = RoomTestFixtures.createRoom(unit, 100L);
        RoomEnterReply reply = unit.enter(new RoomEnterRequest("r1", 100L, 3, roomId, 0L));
        assertTrue(reply.joined());
        assertEquals(0, reply.seat());
        assertEquals("OK", reply.resultCode());
    }

    @Test
    public void enterIsIdempotentForSamePlayer() {
        unit.onLoad();
        String roomId = RoomTestFixtures.createRoom(unit, 100L);
        unit.enter(new RoomEnterRequest("r1", 100L, 3, roomId, 0L));
        RoomEnterReply again = unit.enter(new RoomEnterRequest("r2", 100L, 3, roomId, 0L));
        assertTrue(again.joined());
        assertEquals(0, again.seat());
    }

    @Test
    public void secondAndThirdPlayersTakeNextSeats() {
        unit.onLoad();
        String roomId = RoomTestFixtures.createRoom(unit, 100L);
        unit.enter(new RoomEnterRequest("r1", 100L, 3, roomId, 0L));
        assertEquals(1, unit.enter(new RoomEnterRequest("r2", 101L, 4, roomId, 0L)).seat());
        assertEquals(2, unit.enter(new RoomEnterRequest("r3", 102L, 5, roomId, 0L)).seat());
    }

    @Test
    public void fourthPlayerIsRejectedAsFull() {
        unit.onLoad();
        String roomId = RoomTestFixtures.createRoom(unit, 100L);
        unit.enter(new RoomEnterRequest("r1", 100L, 3, roomId, 0L));
        unit.enter(new RoomEnterRequest("r2", 101L, 4, roomId, 0L));
        unit.enter(new RoomEnterRequest("r3", 102L, 5, roomId, 0L));
        RoomEnterReply fourth = unit.enter(new RoomEnterRequest("r4", 103L, 6, roomId, 0L));
        assertFalse(fourth.joined());
        assertEquals(JoinResult.ROOM_FULL.name(), fourth.resultCode());
        assertEquals(-1, fourth.seat());
    }

    @Test
    public void unknownRoomIsRejected() {
        unit.onLoad();
        RoomEnterReply reply = unit.enter(new RoomEnterRequest("r1", 100L, 3, "nope", 0L));
        assertFalse(reply.joined());
        assertEquals("ROOM_NOT_FOUND", reply.resultCode());
    }

    @Test
    public void invalidRequestIsRejected() {
        unit.onLoad();
        assertFalse(unit.enter(new RoomEnterRequest("r1", 0L, 3, "x", 0L)).joined());
        assertFalse(unit.enter(new RoomEnterRequest("r1", 1L, 3, " ", 0L)).joined());
    }

    @Test
    public void joinPushesStateToSeatedPlayer() {
        unit.onLoad();
        String roomId = RoomTestFixtures.createRoom(unit, 100L);
        pushed.clear();
        // 新房客（不是房主）占用空座：join 成功后会推全量状态。
        unit.enter(new RoomEnterRequest("r1", 101L, 7, roomId, 0L));
        assertTrue(pushed.contains("state"));
    }

    @Test
    public void rejoinOfSeatedPlayerPublishesStateAgain() {
        unit.onLoad();
        String roomId = RoomTestFixtures.createRoom(unit, 100L);
        unit.enter(new RoomEnterRequest("r1", 100L, 7, roomId, 0L));
        pushed.clear();
        // 已在座的玩家重复进房是幂等的 REJOINED；跨服房间收不到会话断开，重连也必须回放全量状态。
        unit.enter(new RoomEnterRequest("r2", 100L, 7, roomId, 0L));
        assertTrue(pushed.contains("state"));
    }

    @Test
    public void readyPushesStateAgain() {
        unit.onLoad();
        String roomId = RoomTestFixtures.createRoom(unit, 100L);
        unit.enter(new RoomEnterRequest("r1", 100L, 7, roomId, 0L));
        pushed.clear();
        unit.manager().ready(roomId, 100L).join();
        assertTrue(pushed.contains("state"));
    }

    @Test
    public void fencedUnitStopsServing() {
        unit.onLoad();
        String roomId = RoomTestFixtures.createRoom(unit, 100L);
        unit.onFenced();
        RoomEnterReply reply = unit.enter(new RoomEnterRequest("r1", 100L, 3, roomId, 0L));
        assertFalse(reply.joined());
        assertEquals("NOT_OWNER", reply.resultCode());
    }

    @Test
    public void unsupportedOperationThrows() {
        unit.onLoad();
        assertThrows(IllegalArgumentException.class, () -> unit.handle("room.unknown", new byte[0]));
    }

    @Test
    public void enterOperationRoundTripsThroughHandle() {
        unit.onLoad();
        String roomId = RoomTestFixtures.createRoom(unit, 100L);
        RoomEnterCodec codec = new RoomEnterCodec();
        byte[] request = codec.encodeRequest(new Object[] {new RoomEnterRequest("r1", 100L, 3, roomId, 0L)});
        RoomEnterReply reply = (RoomEnterReply) codec.decodeReply(unit.handle(RoomCalls.OPERATION_ENTER, request));
        assertTrue(reply.joined());
        assertEquals(0, reply.seat());
    }

    @Test
    public void createIsIdempotentByMatchId() {
        unit.onLoad();
        RoomCreateReply first = unit.create(new RoomCreateRequest("req-1", "m-1", "doudizhu", 100L));
        RoomCreateReply second = unit.create(new RoomCreateRequest("req-2", "m-1", "doudizhu", 100L));
        assertTrue(first.created());
        assertEquals("OK", first.reason());
        assertFalse(second.created());
        assertEquals("同一 matchId 的三次建房必须落到同一张桌", first.roomId(), second.roomId());
        assertEquals(1, unit.manager().roomCount());
    }

    @Test
    public void createRejectsUnknownRoomTypeAndMissingOwner() {
        unit.onLoad();
        assertFalse(unit.create(new RoomCreateRequest("r", "m-x", "no-such-type", 100L)).created());
        assertFalse(unit.create(new RoomCreateRequest("r", "m-y", "doudizhu", 0L)).created());
        assertFalse(unit.create(new RoomCreateRequest("r", " ", "doudizhu", 100L)).created());
    }

    @Test
    public void createOperationRoundTripsThroughHandle() {
        unit.onLoad();
        RoomCreateCodec codec = new RoomCreateCodec();
        byte[] request = codec.encodeRequest(new Object[] {new RoomCreateRequest("r1", "m-9", "doudizhu", 100L)});
        RoomCreateReply reply = (RoomCreateReply) codec.decodeReply(unit.handle(RoomCalls.OPERATION_CREATE, request));
        assertTrue(reply.created());
        assertTrue(reply.roomId().startsWith("doudizhu-"));
    }

    @Test
    public void staleLeaseEpochIsRejectedAsNotOwner() {
        RoomUnit epochUnit = RoomTestFixtures.unit(TestActorExecutors.actorBacked(),
                (roomId, type) -> recordingLinks(), fact -> { }, ownerId -> new ManualTimers(), new Random(1),
                7L, RoomMetrics.NOOP);
        epochUnit.onLoad();
        String roomId = RoomTestFixtures.createRoom(epochUnit, 100L);
        RoomEnterReply stale = epochUnit.enter(new RoomEnterRequest("r1", 100L, 3, roomId, 6L));
        assertFalse(stale.joined());
        assertEquals("旧代次必须回 NOT_OWNER 让调用方刷新路由", "NOT_OWNER", stale.resultCode());
        RoomEnterReply current = epochUnit.enter(new RoomEnterRequest("r2", 100L, 3, roomId, 7L));
        assertTrue(current.joined());
        RoomEnterReply noEpoch = epochUnit.enter(new RoomEnterRequest("r3", 101L, 4, roomId, 0L));
        assertFalse("缺少或过期的代次不得绕过租约栅栏", noEpoch.joined());
        assertEquals("NOT_OWNER", noEpoch.resultCode());
    }

    @Test
    public void staleLeaseEpochIsRejectedForReadyLeaveAndNextRound() {
        RoomUnit epochUnit = RoomTestFixtures.unit(TestActorExecutors.actorBacked(),
                (roomId, type) -> recordingLinks(), fact -> { }, ownerId -> new ManualTimers(), new Random(1),
                7L, RoomMetrics.NOOP);
        epochUnit.onLoad();
        String roomId = RoomTestFixtures.createRoom(epochUnit, 100L);
        assertTrue(epochUnit.enter(new RoomEnterRequest("e1", 100L, 3, roomId, 7L)).joined());
        assertTrue(epochUnit.enter(new RoomEnterRequest("e2", 101L, 4, roomId, 7L)).joined());

        RoomReadyCodec readyCodec = new RoomReadyCodec();
        RoomCommandReply staleReady = (RoomCommandReply) readyCodec.decodeReply(epochUnit.handle(
                RoomCalls.OPERATION_READY, readyCodec.encodeRequest(new Object[] {
                        new RoomReadyRequest("ready-stale", roomId, 100L, 6L)})));
        assertFalse(staleReady.accepted());
        assertEquals("NOT_OWNER", staleReady.resultCode());

        RoomLeaveCodec leaveCodec = new RoomLeaveCodec();
        RoomCommandReply staleLeave = (RoomCommandReply) leaveCodec.decodeReply(epochUnit.handle(
                RoomCalls.OPERATION_LEAVE, leaveCodec.encodeRequest(new Object[] {
                        new RoomLeaveRequest("leave-stale", roomId, 100L, 6L)})));
        assertFalse(staleLeave.accepted());
        assertEquals("NOT_OWNER", staleLeave.resultCode());

        RoomNextRoundCodec nextCodec = new RoomNextRoundCodec();
        RoomCommandReply staleNext = (RoomCommandReply) nextCodec.decodeReply(epochUnit.handle(
                RoomCalls.OPERATION_NEXT_ROUND, nextCodec.encodeRequest(new Object[] {
                        new RoomNextRoundRequest("next-stale", roomId, 100L, 6L)})));
        assertFalse(staleNext.accepted());
        assertEquals("NOT_OWNER", staleNext.resultCode());

        RoomCommandReply currentReady = (RoomCommandReply) readyCodec.decodeReply(epochUnit.handle(
                RoomCalls.OPERATION_READY, readyCodec.encodeRequest(new Object[] {
                        new RoomReadyRequest("ready-current", roomId, 100L, 7L)})));
        assertTrue(currentReady.accepted());
    }

    @Test
    public void roomMetricsObserveLifecycle() {
        List<String> observed = new ArrayList<>();
        RoomMetrics metrics = new RoomMetrics() {
            @Override
            public void roomCreated(String roomType) {
                observed.add("created:" + roomType);
            }

            @Override
            public void roomDismissed(String roomType, String reason) {
                observed.add("dismissed:" + roomType + ":" + reason);
            }
        };
        RoomUnit metricUnit = RoomTestFixtures.unit(TestActorExecutors.actorBacked(),
                (roomId, type) -> recordingLinks(), fact -> { }, ownerId -> new ManualTimers(), new Random(1),
                0L, metrics);
        metricUnit.onLoad();
        String matchId = "m-metric";
        metricUnit.create(new RoomCreateRequest("r", matchId, "doudizhu", 100L));
        assertTrue(observed.contains("created:doudizhu"));
    }

    /** 记录型推送出口：不建协议消息，只记下「发生了什么事件」。 */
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

    /**
     * 手动计时器：只记录到期任务，不立即执行。
     *
     * <p>立即执行会让「开局武装计时器 → 超时 → 再武装」在同步执行器里无限递归；
     * 需要到期效果的用例显式 {@link #fireAll()}。
     */
    static final class ManualTimers implements TimerScheduler {
        private final List<Runnable> pending = new ArrayList<>();

        @Override
        public TimerHandle scheduleOnce(long delayMillis, Runnable task) {
            pending.add(task);
            return () -> pending.remove(task);
        }

        void fireAll() {
            List<Runnable> snapshot = new ArrayList<>(pending);
            pending.clear();
            snapshot.forEach(Runnable::run);
        }
    }
}
