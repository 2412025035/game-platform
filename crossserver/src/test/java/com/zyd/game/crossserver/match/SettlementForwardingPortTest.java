package com.zyd.game.crossserver.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.Test;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.crossserver.GameServerGateway;
import com.zyd.game.crossserver.MailDelivery;
import com.zyd.game.misc.room.core.SettlementFact;
import com.zyd.game.rpc.settlement.SettlementApplyCodec;
import com.zyd.game.rpc.settlement.SettlementApplyRequest;
import com.zyd.game.rpc.settlement.SettlementCalls;
import com.zyd.game.rpc.usermail.MailDeliverRequest;

/**
 * {@link SettlementForwardingPort}：按座位拆分发往各自区服、Fence 后停止、未知区服不兜底、
 * 网关异常不折成成功、幂等键确定性。
 */
public class SettlementForwardingPortTest {

    private final RecordingGateway gateway = new RecordingGateway();

    private final Map<Long, Integer> zoneOfUser = new HashMap<>();

    private final List<String> events = new ArrayList<>();

    private final LogSink logSink = (LogLevel level, String event, Map<String, Object> fields) ->
            events.add(event + " " + fields);

    private boolean fenced;

    private final SettlementForwardingPort port =
            new SettlementForwardingPort(gateway, zoneOfUser, () -> fenced, logSink);

    private static SettlementFact fact(int round, SettlementFact.Participant... participants) {
        return new SettlementFact(SettlementFact.roundIdOf("room-1", round), "room-1", "doudizhu",
                round, 0, "地主胜", new byte[] {7}, List.of(participants));
    }

    @Test
    public void forwardsEachParticipantToOwnZone() {
        zoneOfUser.put(101L, 1);
        zoneOfUser.put(102L, 2);
        zoneOfUser.put(103L, 3);

        port.settled(fact(1, new SettlementFact.Participant(101L, 0, 10L),
                new SettlementFact.Participant(102L, 1, -5L),
                new SettlementFact.Participant(103L, 2, -5L)));

        assertEquals(3, gateway.calls.size());
        assertEquals(List.of(1, 2, 3), gateway.calls.stream().map(Call::zoneId).toList());
        assertEquals(List.of(101L, 102L, 103L), gateway.calls.stream().map(Call::userId).toList());
        assertTrue("每份都必须走实时动作通道", gateway.calls.stream()
                .allMatch(call -> call.operation().equals(SettlementCalls.OPERATION_APPLY)));
    }

    @Test
    public void payloadCarriesPerSeatDeltaAndSharedRoundFields() {
        zoneOfUser.put(101L, 1);

        port.settled(fact(1, new SettlementFact.Participant(101L, 2, -30L)));

        SettlementApplyRequest decoded = (SettlementApplyRequest) new SettlementApplyCodec()
                .decodeRequest(gateway.calls.get(0).payload())[0];
        assertEquals("room-1#1", decoded.roundId());
        assertEquals("room-1", decoded.roomId());
        assertEquals("doudizhu", decoded.roomTypeId());
        assertEquals(101L, decoded.userId());
        assertEquals(2, decoded.seat());
        assertEquals(-30L, decoded.scoreDelta());
        assertEquals(0, decoded.winnerSeat());
        assertEquals("地主胜", decoded.summary());
        assertEquals(7, decoded.detail()[0]);
    }

    @Test
    public void fencedPortForwardsNothing() {
        zoneOfUser.put(101L, 1);
        fenced = true;

        port.settled(fact(1, new SettlementFact.Participant(101L, 0, 10L)));

        assertTrue("被 Fence 的旧实例不得再回源（它可能已经落后于新主）", gateway.calls.isEmpty());
        assertTrue(events.stream().anyMatch(event -> event.contains("reason=fenced")));
    }

    @Test
    public void unknownZoneIsSkippedNotDefaulted() {
        zoneOfUser.put(101L, 1);
        // 102 不在映射里：绝不能落到 0 或默认区，否则分记到别的玩家分片上。
        port.settled(fact(1, new SettlementFact.Participant(101L, 0, 10L),
                new SettlementFact.Participant(102L, 1, -10L)));

        assertEquals(1, gateway.calls.size());
        assertEquals(101L, gateway.calls.get(0).userId());
        assertTrue(events.stream().anyMatch(event -> event.contains("reason=zone-unknown")
                && event.contains("userId=102")));
    }

    @Test
    public void gatewayThrowIsLoggedAndDoesNotStopOtherParticipants() {
        zoneOfUser.put(101L, 1);
        zoneOfUser.put(102L, 2);
        gateway.failSynchronouslyFor = 101L;

        port.settled(fact(1, new SettlementFact.Participant(101L, 0, 10L),
                new SettlementFact.Participant(102L, 1, -10L)));

        assertEquals("一个人的失败不能让别人不入账", 1, gateway.calls.size());
        assertEquals(102L, gateway.calls.get(0).userId());
        assertTrue(events.stream().anyMatch(event -> event.contains(SettlementForwardingPort.EVENT_FORWARD_FAILED)
                && event.contains("userId=101")));
    }

    @Test
    public void asyncFailureIsLoggedNotTreatedAsSuccess() {
        zoneOfUser.put(101L, 1);
        gateway.failAsynchronously = true;

        port.settled(fact(1, new SettlementFact.Participant(101L, 0, 10L)));

        assertTrue("超时 / 断线必须留下失败日志，不能折成成功", events.stream()
                .anyMatch(event -> event.contains(SettlementForwardingPort.EVENT_FORWARD_FAILED)));
        assertTrue(events.stream().noneMatch(event -> event.contains(SettlementForwardingPort.EVENT_FORWARD_DONE)));
    }

    @Test
    public void commandIdIsDeterministicAndDistinctPerUser() {
        SettlementFact fact = fact(1);
        SettlementFact.Participant a = new SettlementFact.Participant(101L, 0, 10L);
        SettlementFact.Participant b = new SettlementFact.Participant(102L, 1, -10L);

        assertEquals(SettlementForwardingPort.commandId(fact, a),
                SettlementForwardingPort.commandId(fact(1, a), a));
        assertNotEquals(SettlementForwardingPort.commandId(fact, a),
                SettlementForwardingPort.commandId(fact, b));
        assertNotEquals("换一局就必须换键，否则第二局会被判成重复",
                SettlementForwardingPort.commandId(fact(1, a), a),
                SettlementForwardingPort.commandId(fact(2, a), a));
    }

    private record Call(int zoneId, long userId, String commandId, String operation, byte[] payload) {
    }

    /** 记录型网关：只记下调用，不连对端。 */
    private static final class RecordingGateway implements GameServerGateway {
        private final List<Call> calls = new ArrayList<>();
        private long failSynchronouslyFor = -1;
        private boolean failAsynchronously;

        @Override
        public MailDelivery deliverMail(int zoneId, MailDeliverRequest request) {
            throw new UnsupportedOperationException("结算不走邮件通道");
        }

        @Override
        public CompletableFuture<byte[]> callUserAction(int zoneId, long userId, String commandId,
                                                       String operation, byte[] payload) {
            if (userId == failSynchronouslyFor) {
                throw new IllegalStateException("route missing");
            }
            calls.add(new Call(zoneId, userId, commandId, operation, payload));
            return failAsynchronously
                    ? CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException("timeout"))
                    : CompletableFuture.completedFuture(new byte[0]);
        }

        @Override
        public void notify(int zoneId, String event, byte[] payload) {
            throw new UnsupportedOperationException("结算不走通知通道");
        }
    }
}
