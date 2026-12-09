package com.zyd.game.rpc.usermail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;

import org.junit.Test;

/**
 * 邮件投递线格式：往返、超长、尾部多余字节、伪造长度、未知版本。
 */
public class MailDeliverCodecTest {

    private final MailDeliverCodec codec = new MailDeliverCodec();

    private static MailDeliverRequest request(String attachments) {
        return new MailDeliverRequest(1001L, "cross:bargain:2026-W50:order-42:1001", "ACTIVITY",
                "砍价成功奖励", "恭喜", attachments, 0L);
    }

    @Test
    public void requestShouldRoundTrip() {
        MailDeliverRequest original = request("currency:1:100;prop:7:2");

        MailDeliverRequest decoded = (MailDeliverRequest) codec.decodeRequest(
                codec.encodeRequest(new Object[] {original}))[0];

        assertEquals(original, decoded);
    }

    @Test
    public void replyShouldRoundTripInAllThreeStates() {
        for (MailDeliverReply original : new MailDeliverReply[] {MailDeliverReply.delivered(42L),
                MailDeliverReply.duplicate(), MailDeliverReply.rejected("MAIL_DISABLED")}) {
            MailDeliverReply decoded = (MailDeliverReply) codec.decodeReply(codec.encodeReply(original));
            assertEquals(original, decoded);
        }
    }

    @Test
    public void oversizedTitleShouldBeRejectedBeforeWriting() {
        MailDeliverRequest huge = new MailDeliverRequest(1L, "cmd", "SYSTEM", "标".repeat(200), "", "", 0L);
        try {
            codec.encodeRequest(new Object[] {huge});
            fail("超长标题必须在编码期拒绝：否则对端按长度分配内存");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("title"));
        }
    }

    @Test
    public void trailingBytesShouldBeRejected() {
        byte[] encoded = codec.encodeRequest(new Object[] {request("")});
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
            out.writeByte(MailDeliverCodec.VERSION);
            out.writeLong(1L);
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
        byte[] payload = ("x").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        payload[0] = 9;
        try {
            codec.decodeRequest(payload);
            fail("未知版本必须拒绝：两端必须同时上线");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("版本不支持"));
        }
    }

    @Test
    public void deliveredFlagShouldSurvive() {
        MailDeliverReply reply = (MailDeliverReply) codec.decodeReply(codec.encodeReply(
                MailDeliverReply.delivered(7L)));
        assertTrue(reply.delivered());
        assertFalse(((MailDeliverReply) codec.decodeReply(codec.encodeReply(
                MailDeliverReply.duplicate()))).delivered());
    }
}
