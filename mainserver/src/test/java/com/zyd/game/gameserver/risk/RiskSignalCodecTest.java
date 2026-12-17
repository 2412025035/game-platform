package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import java.util.Map;

import org.junit.Test;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.RiskSignalResult;

/** 信号编解码：字段齐全、未分类写空串、往返一致。 */
public class RiskSignalCodecTest {

    @Test
    public void encodeDecodeRoundTrip() {
        RiskSignal row = new RiskSignal(10086L, 42L, "90_2_2", CommandType.VALUE, 7L,
                1_700_000_000_000L, 823L, RiskSignalResult.GATE_REJECTED);
        Map<String, Object> encoded = RiskSignal.CODEC.encode(row);
        RiskSignal decoded = RiskSignal.CODEC.decode(encoded);
        assertEquals(row, decoded);
    }

    @Test
    public void unclassifiedCommandTypeIsEmptyStringNotNull() {
        RiskSignal row = new RiskSignal(1L, 0L, "x", null, 1L, 1L, -1L, RiskSignalResult.ALLOWED);
        Map<String, Object> encoded = RiskSignal.CODEC.encode(row);
        assertEquals("", encoded.get("commandType"));
        RiskSignal decoded = RiskSignal.CODEC.decode(encoded);
        assertNull(decoded.commandType());
        assertEquals(-1L, decoded.intervalMs());
    }

    @Test
    public void decodeToleratesMissingOptionalFields() {
        // 老 outbox 行可能没有 accountId：按 0 补齐，不影响回放。
        Map<String, Object> row = Map.of("userId", 1L, "cmd", "x", "seq", 1L,
                "serverTsMs", 2L, "intervalMs", -1L, "result", "ALLOWED");
        RiskSignal decoded = RiskSignal.CODEC.decode(row);
        assertEquals(0L, decoded.accountId());
        assertNull(decoded.commandType());
        assertNotNull(decoded.result());
    }

    @Test(expected = IllegalArgumentException.class)
    public void blankCmdIsRejected() {
        new RiskSignal(1L, 0L, " ", null, 1L, 1L, -1L, RiskSignalResult.ALLOWED);
    }
}
