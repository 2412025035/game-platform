package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertThrows;

import java.util.List;
import java.util.Map;

import org.junit.Test;

/**
 * 策略文本编解码：缺省用默认、未知键报错、往返一致。
 */
public class RiskPolicyCodecTest {

    @Test
    public void emptyTextIsDefaults() {
        assertEquals(RiskPolicy.defaults(), RiskPolicyCodec.decode(null));
        assertEquals(RiskPolicy.defaults(), RiskPolicyCodec.decode("  \n# only a comment\n"));
    }

    @Test
    public void partialFileKeepsDefaultsForMissingKeys() {
        RiskPolicy policy = RiskPolicyCodec.decode("""
                thresholds:
                  accountsForL5: 3
                """);
        assertEquals(3L, policy.thresholds().accountsForL5());
        assertEquals(RiskPolicy.Thresholds.DEFAULT.loginFailuresForL4(), policy.thresholds().loginFailuresForL4());
        assertEquals(RiskPolicy.Trust.DEFAULT, policy.trust());
        assertEquals(RiskPolicy.Mobile.DEFAULT, policy.mobile());
    }

    @Test
    public void decodesTheDocumentedExample() {
        RiskPolicy policy = RiskPolicyCodec.decode("""
                # 每款游戏一份
                thresholds:
                  accountsForL5: 10
                  loginFailuresForL4: 20
                  throttleHitsForL4: 50
                  gateRejectsForL4: 20
                  maxRepeatForL5: 12
                  minIntervalMsForL4: 20
                trust:
                  trustedRequiresRealName: true
                  trustedMinConsecutiveDays: 7
                mobile:
                  maxClockSkewMs: 600000   # 手机 10 分钟
                  powDifficultyByClass:
                    low: 16
                    mid: 18
                    high: 20
                  reportBatchSize: 20
                  reportRetrySeconds: [5, 30, 120]
                """);
        assertEquals(new RiskPolicy.Thresholds(10, 20, 50, 20, 12, 20), policy.thresholds());
        assertEquals(new RiskPolicy.Trust(true, 7), policy.trust());
        assertEquals(600_000L, policy.mobile().maxClockSkewMs());
        assertEquals(Map.of("low", 16, "mid", 18, "high", 20), policy.mobile().powDifficultyByClass());
        assertEquals(20, policy.mobile().reportBatchSize());
        assertEquals(List.of(5, 30, 120), policy.mobile().reportRetrySeconds());
    }

    @Test
    public void encodeDecodeRoundTrips() {
        RiskPolicy policy = new RiskPolicy(new RiskPolicy.Thresholds(4, 5, 6, 7, 8, 9),
                new RiskPolicy.Trust(false, 2),
                new RiskPolicy.Mobile(1234L, Map.of("low", 8, "high", 12), 3, List.of(1, 2)));
        assertEquals(policy, RiskPolicyCodec.decode(RiskPolicyCodec.encode(policy)));
    }

    @Test
    public void unknownSectionKeyOrBadValueIsRejectedWithLine() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> RiskPolicyCodec.decode("thresholds:\n  accountsForL6: 3\n"));
        assertEquals(true, e.getMessage().contains("第 2 行"));
        assertThrows(IllegalArgumentException.class, () -> RiskPolicyCodec.decode("unknown:\n"));
        assertThrows(IllegalArgumentException.class,
                () -> RiskPolicyCodec.decode("thresholds:\n  accountsForL5: ten\n"));
        assertThrows(IllegalArgumentException.class,
                () -> RiskPolicyCodec.decode("trust:\n  trustedRequiresRealName: maybe\n"));
        assertThrows(IllegalArgumentException.class,
                () -> RiskPolicyCodec.decode("mobile:\n  powDifficultyByClass:\n    huge: 10\n"));
        assertThrows(IllegalArgumentException.class,
                () -> RiskPolicyCodec.decode("mobile:\n  reportRetrySeconds: 5, 30\n"));
    }

    @Test
    public void powDifficultyFallsBackToMidForUnknownClass() {
        RiskPolicy.Mobile mobile = new RiskPolicy.Mobile(1000L, Map.of("mid", 17), 1, List.of());
        assertEquals(17, mobile.powDifficultyBits("low"));
        assertEquals(17, mobile.powDifficultyBits("mid"));
        assertEquals(17, mobile.powDifficultyBits(null));
    }
}
