package com.zyd.game.rpc.match;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;

import org.junit.Test;

/**
 * {@link RoomEnterCodec} 的线格式：往返、边界、尾部多余字节与版本。
 *
 * <p>与 {@code MatchCodecTest} 同一套断言口径：长度前缀是攻击面，越界必须在分配前被拒。
 */
public class RoomEnterCodecTest {

    private final RoomEnterCodec codec = new RoomEnterCodec();

    @Test
    public void requestRoundTrips() {
        RoomEnterRequest request = new RoomEnterRequest("req-1", 42L, 7, "doudizhu-1", 9L);
        byte[] payload = codec.encodeRequest(new Object[] {request});
        RoomEnterRequest decoded = (RoomEnterRequest) codec.decodeRequest(payload)[0];
        assertEquals(request, decoded);
        assertEquals(3, RoomEnterCodec.REQUEST_VERSION);
    }

    @Test
    public void replyRoundTrips() {
        RoomEnterReply reply = new RoomEnterReply(true, 2, "OK");
        byte[] payload = codec.encodeReply(reply);
        assertEquals(reply, codec.decodeReply(payload));
    }

    @Test
    public void failedReplyKeepsResultCode() {
        RoomEnterReply reply = new RoomEnterReply(false, -1, "ROOM_FULL");
        RoomEnterReply decoded = (RoomEnterReply) codec.decodeReply(codec.encodeReply(reply));
        assertFalse(decoded.joined());
        assertEquals(-1, decoded.seat());
        assertEquals("ROOM_FULL", decoded.resultCode());
    }

    @Test
    public void requestIdOverLimitIsRejectedBeforeWrite() {
        String tooLong = "x".repeat(MatchWire.MAX_REQUEST_ID_BYTES + 1);
        RoomEnterRequest request = new RoomEnterRequest(tooLong, 1L, 1, "r", 9L);
        assertThrows(IllegalArgumentException.class, () -> codec.encodeRequest(new Object[] {request}));
    }

    @Test
    public void truncatedPayloadIsRejected() {
        byte[] full = codec.encodeRequest(new Object[] {new RoomEnterRequest("r", 1L, 1, "room", 9L)});
        byte[] truncated = Arrays.copyOf(full, full.length - 3);
        assertThrows(IllegalArgumentException.class, () -> codec.decodeRequest(truncated));
    }

    @Test
    public void trailingBytesAreRejected() {
        byte[] full = codec.encodeRequest(new Object[] {new RoomEnterRequest("r", 1L, 1, "room", 9L)});
        byte[] withTrailing = Arrays.copyOf(full, full.length + 1);
        assertThrows(IllegalArgumentException.class, () -> codec.decodeRequest(withTrailing));
    }

    @Test
    public void versionMismatchIsRejected() {
        byte[] full = codec.encodeRequest(new Object[] {new RoomEnterRequest("r", 1L, 1, "room", 9L)});
        full[0] = 99;
        assertThrows(IllegalArgumentException.class, () -> codec.decodeRequest(full));
    }

    @Test
    public void emptyPayloadIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> codec.decodeRequest(new byte[0]));
    }

    @Test
    public void wrongArgumentTypeIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> codec.encodeRequest(new Object[] {"not a request"}));
        assertThrows(IllegalArgumentException.class, () -> codec.encodeRequest(null));
        assertThrows(IllegalArgumentException.class, () -> codec.encodeReply("not a reply"));
    }

    @Test
    public void encodedRequestStartsWithVersionByte() {
        byte[] payload = codec.encodeRequest(new Object[] {new RoomEnterRequest("r", 1L, 1, "room", 9L)});
        assertTrue(payload.length > 0);
        assertArrayEquals(new byte[] {RoomEnterCodec.REQUEST_VERSION}, new byte[] {payload[0]});
    }
}
