package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.Test;

/**
 * 客户端上报校验：时间戳双向偏差、载荷指纹、脏输入。
 */
public class ClientReportValidatorTest {

    private final ClientReportValidator validator = new ClientReportValidator(60_000L);

    private static final long NOW = 1_700_000_000_000L;

    @Test
    public void timestampWithinSkewIsAccepted() {
        assertTrue(validator.timestampAcceptable(NOW, NOW));
        assertTrue(validator.timestampAcceptable(NOW - 59_999L, NOW));
        assertTrue(validator.timestampAcceptable(NOW + 59_999L, NOW));
    }

    @Test
    public void timestampTooOldOrFromTheFutureIsRejected() {
        assertFalse(validator.timestampAcceptable(NOW - 60_001L, NOW));
        assertFalse(validator.timestampAcceptable(NOW + 60_001L, NOW));
        // 0 / 负数就是「没报」：不能当成 1970 年的合法数据。
        assertFalse(validator.timestampAcceptable(0L, NOW));
        assertFalse(validator.timestampAcceptable(-1L, NOW));
    }

    @Test
    public void payloadHashIsLowerHexSha256() {
        String hash = ClientReportValidator.payloadHash("abc".getBytes(StandardCharsets.UTF_8));
        assertEquals(64, hash.length());
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hash);
    }

    @Test
    public void verifyPayloadIsCaseInsensitiveAndReturnsContent() {
        byte[] payload = "{\"cmd\":\"move\"}".getBytes(StandardCharsets.UTF_8);
        String claimed = ClientReportValidator.payloadHash(payload).toUpperCase();

        assertEquals("{\"cmd\":\"move\"}", validator.verifyPayload(payload, claimed).orElseThrow());
    }

    @Test
    public void mismatchedOrMissingHashIsRejected() {
        byte[] payload = "x".getBytes(StandardCharsets.UTF_8);
        assertTrue(validator.verifyPayload(payload, "deadbeef").isEmpty());
        assertTrue(validator.verifyPayload(payload, " ").isEmpty());
        assertTrue(validator.verifyPayload(payload, null).isEmpty());
        assertTrue(validator.verifyPayload(null, "abc").isEmpty());
    }

    @Test(expected = IllegalArgumentException.class)
    public void nonPositiveSkewIsRejected() {
        new ClientReportValidator(0);
    }
}
