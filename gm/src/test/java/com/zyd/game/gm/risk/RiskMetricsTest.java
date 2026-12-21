package com.zyd.game.gm.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * 看板指标的口径：比率、分母为 0、分布占比。
 */
class RiskMetricsTest {

    private static Map<String, Long> counts(Object... pairs) {
        Map<String, Long> out = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            out.put((String) pairs[i], ((Number) pairs[i + 1]).longValue());
        }
        return out;
    }

    @Test
    void confirmRateCountsBannedAndApprovedOverDecided() {
        // 已处理 = 2 + 1 + 1 = 4，其中确认 3。
        assertEquals(0.75,
                RiskMetrics.confirmRate(counts("BANNED", 2, "APPROVED", 1, "DISMISSED", 1)));
    }

    @Test
    void falsePositiveRateIsTheComplementOfConfirmRate() {
        Map<String, Long> byStatus = counts("BANNED", 2, "APPROVED", 1, "DISMISSED", 1);
        assertEquals(0.25, RiskMetrics.falsePositiveRate(byStatus));
        assertEquals(1.0, RiskMetrics.confirmRate(byStatus)
                + RiskMetrics.falsePositiveRate(byStatus), 1e-9);
    }

    @Test
    void zeroDenominatorYieldsZeroNotNaN() {
        assertEquals(0.0, RiskMetrics.confirmRate(Map.of()));
        assertEquals(0.0, RiskMetrics.falsePositiveRate(null));
        assertEquals(0.0, RiskMetrics.appealAcceptRate(Map.of()));
    }

    @Test
    void appealAcceptRateCountsAcceptedOverDecided() {
        assertEquals(0.5, RiskMetrics.appealAcceptRate(counts("ACCEPTED", 1, "REJECTED", 1)));
        // 待处理的不进分母。
        assertEquals(1.0,
                RiskMetrics.appealAcceptRate(counts("ACCEPTED", 3, "REJECTED", 0, "PENDING", 99)));
    }

    @Test
    void sharesKeepOrderAndHandleZeroTotal() {
        Map<String, Double> shares = RiskMetrics.shares(counts("L5", 3, "L4", 1));
        assertEquals(0.75, shares.get("L5"));
        assertEquals(0.25, shares.get("L4"));
        assertEquals(java.util.List.of("L5", "L4"), new java.util.ArrayList<>(shares.keySet()));
        assertEquals(Map.of("L5", 0.0), RiskMetrics.shares(counts("L5", 0)));
    }
}
