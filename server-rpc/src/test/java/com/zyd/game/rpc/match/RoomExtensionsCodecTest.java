package com.zyd.game.rpc.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * 匹配链路新增的线格式：{@code room.create}、{@code match.found} 通知、{@code 2_103.route}
 * 以及 {@code room.enter} 的代次字段。
 */
public class RoomExtensionsCodecTest {

    @Test
    public void roomCreateRequestAndReplyRoundTrip() {
        RoomCreateCodec codec = new RoomCreateCodec();
        RoomCreateRequest request = new RoomCreateRequest("req-1", "m-abc", "doudizhu", 100L);
        byte[] payload = codec.encodeRequest(new Object[] {request});
        assertEquals(request, codec.decodeRequest(payload)[0]);
        RoomCreateReply reply = new RoomCreateReply(true, "doudizhu-1", "OK");
        assertEquals(reply, codec.decodeReply(codec.encodeReply(reply)));
        RoomCreateReply existing = new RoomCreateReply(false, "doudizhu-1", "OK");
        assertEquals(existing, codec.decodeReply(codec.encodeReply(existing)));
    }

    @Test
    public void roomCreateCodecRejectsVersionDriftAndTrailingBytes() {
        RoomCreateCodec codec = new RoomCreateCodec();
        byte[] full = codec.encodeRequest(new Object[] {new RoomCreateRequest("r", "m", "doudizhu", 1L)});
        byte[] withTrailing = Arrays.copyOf(full, full.length + 1);
        assertThrows(IllegalArgumentException.class, () -> codec.decodeRequest(withTrailing));
        byte[] wrongVersion = full.clone();
        wrongVersion[0] = 9;
        assertThrows(IllegalArgumentException.class, () -> codec.decodeRequest(wrongVersion));
        assertThrows(IllegalArgumentException.class, () -> codec.decodeRequest(new byte[0]));
    }

    @Test
    public void roomEnterCarriesLeaseEpochWithoutRoomTypeAndBumpsRequestVersion() {
        assertTrue(RoomEnterCodec.REQUEST_VERSION >= 3);
        RoomEnterCodec codec = new RoomEnterCodec();
        RoomEnterRequest request = new RoomEnterRequest("r", 42L, 7, "doudizhu-1", 9L);
        byte[] payload = codec.encodeRequest(new Object[] {request});
        assertEquals(request, codec.decodeRequest(payload)[0]);

        // 旧版本的进房载荷（含已删除的 roomType）必须被明确拒绝。
        for (int oldVersion : new int[] {1, 2}) {
            byte[] old = payload.clone();
            old[0] = (byte) oldVersion;
            assertThrows(IllegalArgumentException.class, () -> codec.decodeRequest(old));
        }
    }

    @Test
    public void semanticRoomOperationCodecsRoundTrip() {
        assertEquals(2, RoomLeaveCodec.REQUEST_VERSION);
        assertEquals(2, RoomReadyCodec.REQUEST_VERSION);
        assertEquals(2, RoomNextRoundCodec.REQUEST_VERSION);
        RoomLeaveCodec leave = new RoomLeaveCodec();
        RoomLeaveRequest leaveRequest = new RoomLeaveRequest("l-1", "room-1", 42L, 9L);
        byte[] leavePayload = leave.encodeRequest(new Object[] {leaveRequest});
        assertEquals(leaveRequest, leave.decodeRequest(leavePayload)[0]);
        assertOldVersionRejected(leave, leavePayload);
        assertEquals(new RoomCommandReply(true, "OK"), leave.decodeReply(leave.encodeReply(
                new RoomCommandReply(true, "OK"))));
        assertEquals(new RoomCommandReply(false, "NOT_IN_ROOM"), leave.decodeReply(leave.encodeReply(
                new RoomCommandReply(false, "NOT_IN_ROOM"))));

        RoomReadyCodec ready = new RoomReadyCodec();
        RoomReadyRequest readyRequest = new RoomReadyRequest("r-1", "room-1", 42L, 9L);
        byte[] readyPayload = ready.encodeRequest(new Object[] {readyRequest});
        assertEquals(readyRequest, ready.decodeRequest(readyPayload)[0]);
        assertOldVersionRejected(ready, readyPayload);
        assertEquals(new RoomCommandReply(false, "ILLEGAL_PHASE"), ready.decodeReply(ready.encodeReply(
                new RoomCommandReply(false, "ILLEGAL_PHASE"))));

        RoomNextRoundCodec next = new RoomNextRoundCodec();
        RoomNextRoundRequest nextRequest = new RoomNextRoundRequest("n-1", "room-1", 42L, 9L);
        byte[] nextPayload = next.encodeRequest(new Object[] {nextRequest});
        assertEquals(nextRequest, next.decodeRequest(nextPayload)[0]);
        assertOldVersionRejected(next, nextPayload);
        assertEquals(new RoomCommandReply(true, "OK"), next.decodeReply(next.encodeReply(
                new RoomCommandReply(true, "OK"))));

        RoomGameCommandCodec game = new RoomGameCommandCodec();
        RoomGameCommandRequest gameRequest = new RoomGameCommandRequest("g-1", 42L, "room-1", "3_0",
                new byte[] {1, 2, 3}, 9L);
        RoomGameCommandRequest decoded = (RoomGameCommandRequest) game.decodeRequest(
                game.encodeRequest(new Object[] {gameRequest}))[0];
        assertEquals(gameRequest.requestId(), decoded.requestId());
        assertEquals(gameRequest.userId(), decoded.userId());
        assertEquals(gameRequest.roomId(), decoded.roomId());
        assertEquals(gameRequest.gameCmd(), decoded.gameCmd());
        assertEquals(gameRequest.leaseEpoch(), decoded.leaseEpoch());
        org.junit.Assert.assertArrayEquals(gameRequest.payload(), decoded.payload());
        assertEquals(new RoomCommandReply(false, "NOT_OWNER"),
                game.decodeReply(game.encodeReply(new RoomCommandReply(false, "NOT_OWNER"))));
        assertThrows(IllegalArgumentException.class, () -> game.encodeRequest(new Object[] {
                new RoomGameCommandRequest("r", 1L, "room", "3_0",
                        new byte[RoomGameCommandCodec.MAX_PAYLOAD_BYTES + 1], 0L)}));
    }

    private static void assertOldVersionRejected(com.zyd.game.rpc.peer.contract.PeerMethodCodec codec,
                                                 byte[] payload) {
        byte[] old = payload.clone();
        old[0] = 1;
        assertThrows(IllegalArgumentException.class, () -> codec.decodeRequest(old));
    }

    @Test
    public void purposesAreNeutralAndSemanticRoomOpsRegistered() {
        assertEquals("room", RoomCalls.PURPOSE);
        assertEquals("match", MatchCalls.PURPOSE);
        java.util.Set<String> codecKeys = RoomCalls.codecs().keySet();
        assertEquals(java.util.Set.of("create", "enter", "enterByTicket", "leave", "ready", "nextRound",
                "gameCommand"), codecKeys);
        assertEquals(com.zyd.game.rpc.peer.contract.PeerContracts.operationOf(RoomContract.class,
                RoomCalls.METHOD_GAME_COMMAND), RoomCalls.OPERATION_GAME_COMMAND);
    }

    @Test
    public void matchFoundNoticeRoundTrips() {
        MatchFoundCodec codec = new MatchFoundCodec();
        MatchFoundNotice notice = new MatchFoundNotice("m-1", "doudizhu", MatchCalls.LINK_MODE_GATEWAY,
                List.of(new MatchFoundNotice.Member(100L, 11), new MatchFoundNotice.Member(101L, 12),
                        new MatchFoundNotice.Member(102L, 13)));
        byte[] payload = codec.encode(notice);
        assertEquals(notice, codec.decode(payload));
    }

    @Test
    public void matchFoundCodecRejectsHugeMemberCountAndEmptyPayload() {
        MatchFoundCodec codec = new MatchFoundCodec();
        assertThrows(IllegalArgumentException.class, () -> codec.decode(new byte[0]));
        // 手造一个成员数 = 1_000_000 的载荷：必须在分配前被上限拒绝。
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        java.io.DataOutputStream data = new java.io.DataOutputStream(out);
        try {
            data.writeByte(MatchFoundCodec.VERSION);
            data.writeInt(1);
            data.write('m');
            data.writeInt(7);
            data.write("doudizhu".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            data.writeInt(1);
            data.write('A');
            data.writeInt(1_000_000);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        assertThrows(IllegalArgumentException.class, () -> codec.decode(out.toByteArray()));
    }

    @Test
    public void ticketEnterRequestAndReplyRoundTrip() {
        RoomTicketEnterCodec codec = new RoomTicketEnterCodec();
        RoomTicketEnterRequest request = new RoomTicketEnterRequest("req-9", "nonce-abcdefgh", 11);
        assertEquals(request, codec.decodeRequest(codec.encodeRequest(new Object[] {request}))[0]);

        RoomTicketEnterReply ok = new RoomTicketEnterReply(true, 2, "OK", "doudizhu-1", 7L);
        assertEquals(ok, codec.decodeReply(codec.encodeReply(ok)));
        RoomTicketEnterReply rejected = RoomTicketEnterReply.rejected("TICKET_REPLAYED");
        assertEquals(rejected, codec.decodeReply(codec.encodeReply(rejected)));

        byte[] payload = codec.encodeRequest(new Object[] {request});
        byte[] wrongVersion = payload.clone();
        wrongVersion[0] = 2;
        assertThrows(IllegalArgumentException.class, () -> codec.decodeRequest(wrongVersion));
        byte[] withTrailing = Arrays.copyOf(payload, payload.length + 1);
        assertThrows(IllegalArgumentException.class, () -> codec.decodeRequest(withTrailing));
        assertThrows(IllegalArgumentException.class, () -> codec.decodeReply(new byte[0]));
    }

    @Test
    public void matchResultRouteFormatsAndParses() {
        MatchResultRoute route = new MatchResultRoute(RoomCalls.PURPOSE, 3L, 1, "cross-1", 7L);
        String text = route.format();
        assertEquals(route, MatchResultRoute.parse(text).orElseThrow());
        assertTrue(text.contains("purpose=room"));
        assertFalse(MatchResultRoute.parse("purpose=room;snapshotVersion=3").isPresent());
        assertFalse(MatchResultRoute.parse("purpose=room;snapshotVersion=3;groupIndex=1;ownerNodeId=cross-1;"
                + "ownerEpoch=7;extra=x").isPresent());
        assertFalse(MatchResultRoute.parse("purpose=room;snapshotVersion=x;groupIndex=1;ownerNodeId=c;"
                + "ownerEpoch=7").isPresent());
    }
}
