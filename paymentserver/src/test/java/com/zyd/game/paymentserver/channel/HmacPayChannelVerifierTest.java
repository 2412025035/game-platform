package com.zyd.game.paymentserver.channel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** HMAC 渠道：正确签名通过、错误签名拒绝、未配密钥拒绝（绝不跳过验签）、重放窗口。 */
class HmacPayChannelVerifierTest {

    private static final String SECRET = "test-secret";

    private static byte[] body(String status, String timestamp) {
        return ("orderId=ORD-1&thirdOrderId=T-1&amountCent=600&status=" + status
                + (timestamp == null ? "" : "&timestamp=" + timestamp)).getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void validSignatureIsAccepted() {
        HmacPayChannelVerifier verifier = new HmacPayChannelVerifier(SECRET, 300);
        byte[] raw = body("SUCCESS", null);
        PayChannelVerifier.Parsed parsed = verifier.parse(raw,
                new RequestHeaders(Map.of(HmacPayChannelVerifier.SIGN_HEADER, verifier.sign(raw))), 1_000L);

        assertTrue(parsed.isOk());
        assertEquals("ORD-1", parsed.notification().orderId());
        assertEquals("T-1", parsed.notification().thirdOrderId());
        assertEquals(600L, parsed.notification().amountCent());
        assertTrue(parsed.notification().paid());
    }

    @Test
    void wrongSignatureIsRejected() {
        HmacPayChannelVerifier verifier = new HmacPayChannelVerifier(SECRET, 300);
        PayChannelVerifier.Parsed parsed = verifier.parse(body("SUCCESS", null),
                new RequestHeaders(Map.of(HmacPayChannelVerifier.SIGN_HEADER, "deadbeef")), 1_000L);

        assertFalse(parsed.isOk());
        assertEquals("BAD_SIGN", parsed.outcome());
    }

    @Test
    void missingSecretNeverSkipsVerification() {
        // 参考实现的教训：验签被注释掉，任何人都能伪造回调。未配密钥必须一律拒绝。
        HmacPayChannelVerifier verifier = new HmacPayChannelVerifier("", 300);
        PayChannelVerifier.Parsed parsed = verifier.parse(body("SUCCESS", null),
                new RequestHeaders(Map.of(HmacPayChannelVerifier.SIGN_HEADER, "")), 1_000L);

        assertFalse(parsed.isOk());
        assertEquals("BAD_SIGN", parsed.outcome());
    }

    @Test
    void staleTimestampIsRejected() {
        HmacPayChannelVerifier verifier = new HmacPayChannelVerifier(SECRET, 300);
        long nowMs = 1_000_000_000L;
        byte[] raw = body("SUCCESS", Long.toString(nowMs / 1000 - 301));
        PayChannelVerifier.Parsed parsed = verifier.parse(raw,
                new RequestHeaders(Map.of(HmacPayChannelVerifier.SIGN_HEADER, verifier.sign(raw))), nowMs);

        assertFalse(parsed.isOk());
        assertEquals("STALE_TIMESTAMP", parsed.outcome());
    }

    @Test
    void nonPaidStatusIsParsedButNotPaid() {
        HmacPayChannelVerifier verifier = new HmacPayChannelVerifier(SECRET, 300);
        byte[] raw = body("FAILED", null);
        PayChannelVerifier.Parsed parsed = verifier.parse(raw,
                new RequestHeaders(Map.of(HmacPayChannelVerifier.SIGN_HEADER, verifier.sign(raw))), 1_000L);

        assertTrue(parsed.isOk());
        assertFalse(parsed.notification().paid());
    }
}
