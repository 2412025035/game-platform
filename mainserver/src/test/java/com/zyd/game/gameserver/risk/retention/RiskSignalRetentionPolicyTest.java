package com.zyd.game.gameserver.risk.retention;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

/** 保留策略：按天换算截止时刻、边界校验。 */
public class RiskSignalRetentionPolicyTest {

    @Test
    public void cutoffIsNowMinusRetentionDays() {
        RiskSignalRetentionPolicy policy = new RiskSignalRetentionPolicy(7, 100);
        long now = 10 * RiskSignalRetentionPolicy.DAY_MS;
        assertEquals(now - 7 * RiskSignalRetentionPolicy.DAY_MS, policy.cutoffMs(now));
    }

    @Test
    public void zeroDaysIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new RiskSignalRetentionPolicy(0, 100));
    }

    @Test
    public void hugeDaysIsRejectedToCatchMillisecondsMistake() {
        assertThrows(IllegalArgumentException.class, () -> new RiskSignalRetentionPolicy(365_001, 100));
    }

    @Test
    public void batchSizeMustBeInRange() {
        assertThrows(IllegalArgumentException.class, () -> new RiskSignalRetentionPolicy(1, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new RiskSignalRetentionPolicy(1, RiskSignalRetentionPolicy.MAX_BATCH_SIZE + 1));
    }

    @Test
    public void defaultsAreSane() {
        assertEquals(30L, RiskSignalRetentionPolicy.DEFAULT_RETENTION_DAYS);
        assertEquals(2_000, RiskSignalRetentionPolicy.DEFAULT_BATCH_SIZE);
    }
}
