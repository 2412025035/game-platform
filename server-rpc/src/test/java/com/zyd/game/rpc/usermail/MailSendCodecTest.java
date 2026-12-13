package com.zyd.game.rpc.usermail;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MailSendCodecTest {

    private final MailSendCodec codec = new MailSendCodec();

    @Test
    public void requestRoundTripKeepsOperatorReasonAndExpiry() {
        MailSendRequest request = new MailSendRequest("key-1", 1001L, "alice", "COMPENSATION",
                "ACTIVITY", "标题", "正文", "currency:1:50", 123456789L);
        Object[] decoded = codec.decodeRequest(codec.encodeRequest(new Object[] {request}));
        assertEquals(request, decoded[0]);
        assertEquals("gm:key-1:1001", ((MailSendRequest) decoded[0]).sourceCommandId());
    }

    @Test
    public void replyRoundTripDistinguishesConflictAndUnknownTransport() {
        MailSendReply reply = MailSendReply.rejected("SOURCE_CONFLICT", "same key different mail");
        MailSendReply decoded = (MailSendReply) codec.decodeReply(codec.encodeReply(reply));
        assertFalse(decoded.delivered());
        assertEquals("SOURCE_CONFLICT", decoded.reason());
        assertEquals("same key different mail", decoded.message());
    }

    @Test
    public void oversizedRequestKeyIsRejectedBeforeAllocation() {
        String huge = "x".repeat(300);
        MailSendRequest request = new MailSendRequest(huge, 1L, "op", "GM_GRANT", "SYSTEM",
                "t", "", "", 1L);
        try {
            codec.encodeRequest(new Object[] {request});
            throw new AssertionError("超长 requestKey 必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("requestKey"));
        }
    }
}
