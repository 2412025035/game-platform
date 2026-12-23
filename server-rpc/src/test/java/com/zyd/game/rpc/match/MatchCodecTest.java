package com.zyd.game.rpc.match;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

/**
 * {@link MatchJoinCodec} / {@link MatchCancelCodec} 的线格式回归：
 * 往返一致、越界长度被拒、尾部多余字节被拒、版本不符被拒。
 */
public class MatchCodecTest {

    private final MatchJoinCodec joinCodec = new MatchJoinCodec();
    private final MatchCancelCodec cancelCodec = new MatchCancelCodec();

    @Test
    public void joinRequestRoundTrips() {
        MatchJoinRequest request = new MatchJoinRequest("req-1", 42L, 7, "ddz-classic", 1234, 1_700_000_000_000L);
        byte[] payload = joinCodec.encodeRequest(new Object[] {request});
        Object[] decoded = joinCodec.decodeRequest(payload);
        assertEquals(1, decoded.length);
        assertEquals(request, decoded[0]);
    }

    @Test
    public void joinReplyRoundTrips() {
        MatchJoinReply reply = new MatchJoinReply(true, 3, "OK");
        byte[] payload = joinCodec.encodeReply(reply);
        assertEquals(reply, joinCodec.decodeReply(payload));
    }

    @Test
    public void joinReplyNotAcceptedRoundTrips() {
        MatchJoinReply reply = new MatchJoinReply(false, 0, "FULL");
        assertEquals(reply, joinCodec.decodeReply(joinCodec.encodeReply(reply)));
    }

    @Test
    public void cancelRequestRoundTrips() {
        MatchCancelRequest request = new MatchCancelRequest("req-2", 99L, "ddz-classic", 4);
        byte[] payload = cancelCodec.encodeRequest(new Object[] {request});
        Object[] decoded = cancelCodec.decodeRequest(payload);
        assertEquals(1, decoded.length);
        assertEquals(request, decoded[0]);
    }

    @Test
    public void cancelReplyRoundTrips() {
        MatchCancelReply reply = new MatchCancelReply(true, "OK");
        assertEquals(reply, cancelCodec.decodeReply(cancelCodec.encodeReply(reply)));
    }

    @Test
    public void cancelReplyIdempotentNotInQueue() {
        // 幂等：玩家不在队列里也视为已取消，cancelled=false 但 reason=OK
        MatchCancelReply reply = new MatchCancelReply(false, "OK");
        MatchCancelReply decoded = (MatchCancelReply) cancelCodec.decodeReply(cancelCodec.encodeReply(reply));
        assertFalse(decoded.cancelled());
        assertEquals("OK", decoded.reason());
    }

    @Test
    public void joinRequestRejectsOversizedField() {
        String tooLong = "x".repeat(MatchWire.MAX_REQUEST_ID_BYTES + 1);
        MatchJoinRequest request = new MatchJoinRequest(tooLong, 1L, 1, "ddz", 0, 0L);
        assertThrows(IllegalArgumentException.class, () -> joinCodec.encodeRequest(new Object[] {request}));
    }

    @Test
    public void joinRequestRejectsTrailingBytes() {
        byte[] payload = joinCodec.encodeRequest(
                new Object[] {new MatchJoinRequest("r", 1L, 1, "ddz", 0, 0L)});
        byte[] withTrailing = new byte[payload.length + 1];
        System.arraycopy(payload, 0, withTrailing, 0, payload.length);
        assertThrows(IllegalArgumentException.class, () -> joinCodec.decodeRequest(withTrailing));
    }

    @Test
    public void joinRequestRejectsWrongVersion() {
        byte[] payload = joinCodec.encodeRequest(
                new Object[] {new MatchJoinRequest("r", 1L, 1, "ddz", 0, 0L)});
        payload[0] = (byte) (MatchJoinCodec.REQUEST_VERSION + 1);
        assertThrows(IllegalArgumentException.class, () -> joinCodec.decodeRequest(payload));
    }

    @Test
    public void joinRequestRejectsEmptyPayload() {
        assertThrows(IllegalArgumentException.class, () -> joinCodec.decodeRequest(new byte[0]));
    }

    @Test
    public void cancelRequestRejectsOversizedField() {
        String tooLong = "x".repeat(MatchWire.MAX_ROOM_TYPE_BYTES + 1);
        MatchCancelRequest request = new MatchCancelRequest("r", 1L, tooLong, 0);
        assertThrows(IllegalArgumentException.class, () -> cancelCodec.encodeRequest(new Object[] {request}));
    }

    @Test
    public void cancelRequestRejectsTrailingBytes() {
        byte[] payload = cancelCodec.encodeRequest(new Object[] {new MatchCancelRequest("r", 1L, "ddz", 0)});
        byte[] withTrailing = new byte[payload.length + 1];
        System.arraycopy(payload, 0, withTrailing, 0, payload.length);
        assertThrows(IllegalArgumentException.class, () -> cancelCodec.decodeRequest(withTrailing));
    }

    @Test
    public void joinCodecRejectsWrongArgumentType() {
        assertThrows(IllegalArgumentException.class, () -> joinCodec.encodeRequest(new Object[] {"not-a-request"}));
    }

    @Test
    public void cancelCodecRejectsWrongReplyType() {
        assertThrows(IllegalArgumentException.class, () -> cancelCodec.encodeReply("not-a-reply"));
    }

    @Test
    public void callsExposeBothCodecs() {
        assertEquals(2, MatchCalls.codecs().size());
        assertTrue(MatchCalls.codecs().containsKey(MatchCalls.METHOD_JOIN));
        assertTrue(MatchCalls.codecs().containsKey(MatchCalls.METHOD_CANCEL));
        assertEquals("match.join", MatchCalls.OPERATION_JOIN);
        assertEquals("match.cancel", MatchCalls.OPERATION_CANCEL);
    }
}
