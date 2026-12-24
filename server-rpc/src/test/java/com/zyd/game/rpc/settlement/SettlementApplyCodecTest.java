package com.zyd.game.rpc.settlement;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;

import org.junit.Test;

/**
 * 结算线格式：往返、超长字段、尾部多余字节、伪造长度、未知版本、细节字节不被共享。
 */
public class SettlementApplyCodecTest {

    private final SettlementApplyCodec codec = new SettlementApplyCodec();

    private static SettlementApplyRequest request(byte[] detail) {
        return new SettlementApplyRequest("room-1#3", "room-1", "doudizhu", 1001L, 2, -30L, 1,
                "地主胜", detail);
    }

    @Test
    public void requestShouldRoundTrip() {
        SettlementApplyRequest original = request(new byte[] {1, 2, 3});

        SettlementApplyRequest decoded = (SettlementApplyRequest) codec.decodeRequest(
                codec.encodeRequest(new Object[] {original}))[0];

        // record 的 equals 对 byte[] 是按引用比较的，所以逐字段断言再单独比细节字节。
        assertEquals(original.roundId(), decoded.roundId());
        assertEquals(original.roomId(), decoded.roomId());
        assertEquals(original.roomTypeId(), decoded.roomTypeId());
        assertEquals(original.userId(), decoded.userId());
        assertEquals(original.seat(), decoded.seat());
        assertEquals(original.scoreDelta(), decoded.scoreDelta());
        assertEquals(original.winnerSeat(), decoded.winnerSeat());
        assertEquals(original.summary(), decoded.summary());
        assertArrayEquals(original.detail(), decoded.detail());
    }

    @Test
    public void replyShouldRoundTripInAllStates() {
        for (SettlementApplyReply original : new SettlementApplyReply[] {SettlementApplyReply.applied(120L),
                SettlementApplyReply.duplicate(), SettlementApplyReply.rejected("COMMAND_CONFLICT")}) {
            SettlementApplyReply decoded = (SettlementApplyReply) codec.decodeReply(codec.encodeReply(original));
            assertEquals(original, decoded);
        }
    }

    @Test
    public void oversizedRoundIdShouldBeRejectedBeforeWriting() {
        SettlementApplyRequest huge = new SettlementApplyRequest("r".repeat(200), "room-1", "doudizhu", 1L, 0,
                0L, -1, "", new byte[0]);
        try {
            codec.encodeRequest(new Object[] {huge});
            fail("超长 roundId 必须在编码期拒绝：否则对端按长度分配内存");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("roundId"));
        }
    }

    @Test
    public void trailingBytesShouldBeRejected() {
        byte[] encoded = codec.encodeRequest(new Object[] {request(new byte[0])});
        byte[] extended = new byte[encoded.length + 1];
        System.arraycopy(encoded, 0, extended, 0, encoded.length);
        try {
            codec.decodeRequest(extended);
            fail("尾部多余字节说明两端版本不一致，必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("未消费"));
        }
    }

    @Test
    public void forgedLengthShouldBeRejectedWithoutAllocating() throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(buffer)) {
            out.writeByte(SettlementApplyCodec.VERSION);
            out.writeInt(Integer.MAX_VALUE);
        }
        try {
            codec.decodeRequest(buffer.toByteArray());
            fail("伪造的长度必须在分配前被拒绝（否则 4 字节就能让对端分配 2GB）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("长度非法"));
        }
    }

    @Test
    public void unknownVersionShouldBeRejected() {
        byte[] payload = new byte[] {9, 0, 0, 0, 0};
        try {
            codec.decodeRequest(payload);
            fail("未知版本必须拒绝：两端必须同时上线");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("版本不支持"));
        }
    }

    @Test
    public void duplicateReplyIsNotReportedAsApplied() {
        SettlementApplyReply reply = (SettlementApplyReply) codec.decodeReply(
                codec.encodeReply(SettlementApplyReply.duplicate()));
        assertFalse(reply.applied());
        assertEquals("DUPLICATE", reply.reason());
    }

    @Test
    public void detailAccessorReturnsACopy() {
        byte[] detail = {1, 2, 3};
        SettlementApplyRequest original = request(detail);
        detail[0] = 9;
        assertEquals("构造时必须拷贝：外部改数组不能改到请求", 1, original.detail()[0]);
        original.detail()[0] = 7;
        assertEquals("读出时也必须拷贝：改返回值不能改到请求", 1, original.detail()[0]);
    }

    private static void assertArrayEquals(byte[] expected, byte[] actual) {
        org.junit.Assert.assertArrayEquals(expected, actual);
    }
}
