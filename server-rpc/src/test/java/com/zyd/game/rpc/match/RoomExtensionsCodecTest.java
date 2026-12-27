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
    public void roomEnterCarriesLeaseEpochAndBumpsRequestVersion() {
        assertTrue(RoomEnterCodec.REQUEST_VERSION >= 2);
        RoomEnterCodec codec = new RoomEnterCodec();
        RoomEnterRequest request = new RoomEnterRequest("r", 42L, 7, "doudizhu-1", "doudizhu", 9L);
        byte[] payload = codec.encodeRequest(new Object[] {request});
        assertEquals(request, codec.decodeRequest(payload)[0]);

        // 版本 1 的进房载荷（缺代次）必须被明确拒绝，而不是当作代次 0 放过。
        byte[] oldVersion = payload.clone();
        oldVersion[0] = 1;
        assertThrows(IllegalArgumentException.class, () -> codec.decodeRequest(oldVersion));
    }

    @Test
    public void roomCommandRequestRoundTripsAndRejectsOversizePayload() {
        RoomCommandCodec codec = new RoomCommandCodec();
        RoomCommandRequest request = new RoomCommandRequest("r-1", 42L, "doudizhu-1", "3_0",
                new byte[] {1, 2, 3}, 9L);
        RoomCommandRequest decoded = (RoomCommandRequest) codec.decodeRequest(
                codec.encodeRequest(new Object[] {request}))[0];
        assertEquals(request.requestId(), decoded.requestId());
        assertEquals(request.userId(), decoded.userId());
        assertEquals(request.roomId(), decoded.roomId());
        assertEquals(request.cmd(), decoded.cmd());
        assertEquals(request.leaseEpoch(), decoded.leaseEpoch());
        org.junit.Assert.assertArrayEquals(request.payload(), decoded.payload());
        assertEquals(new RoomCommandReply(false, "NOT_OWNER"),
                codec.decodeReply(codec.encodeReply(new RoomCommandReply(false, "NOT_OWNER"))));
        assertThrows(IllegalArgumentException.class, () -> codec.encodeRequest(new Object[] {
                new RoomCommandRequest("r", 1L, "room", "3_0",
                        new byte[RoomCommandCodec.MAX_PAYLOAD_BYTES + 1], 0L)}));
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
        assertTrue(text.contains("purpose=ddz-room"));
        assertFalse(MatchResultRoute.parse("purpose=ddz-room;snapshotVersion=3").isPresent());
        assertFalse(MatchResultRoute.parse("purpose=ddz-room;snapshotVersion=3;groupIndex=1;ownerNodeId=cross-1;"
                + "ownerEpoch=7;extra=x").isPresent());
        assertFalse(MatchResultRoute.parse("purpose=ddz-room;snapshotVersion=x;groupIndex=1;ownerNodeId=c;"
                + "ownerEpoch=7").isPresent());
    }
}
