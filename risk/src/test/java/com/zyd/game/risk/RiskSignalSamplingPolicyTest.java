package com.zyd.game.risk;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskSignalSamplingPolicy;

/** 采样：风险高的全采、风险低的重采；确定性（同一事件同一结论）。 */
public class RiskSignalSamplingPolicyTest {

    @Test
    public void valueCommandsAreFullySampled() {
        RiskSignalSamplingPolicy policy = new RiskSignalSamplingPolicy(0.0, 1.0, 1.0);
        assertTrue(policy.sample(1L, "90_2_2", 1L, RiskLevel.L0_NORMAL, CommandType.VALUE, false));
    }

    @Test
    public void disposedPlayersAreFullySampled() {
        RiskSignalSamplingPolicy policy = new RiskSignalSamplingPolicy(0.0, 0.0, 1.0);
        assertTrue(policy.sample(1L, "0_3", 1L, RiskLevel.L2_THROTTLE, CommandType.GAMEPLAY, false));
    }

    @Test
    public void normalPlayerUsesNormalRate() {
        RiskSignalSamplingPolicy none = new RiskSignalSamplingPolicy(0.0, 1.0, 1.0);
        assertFalse(none.sample(1L, "0_3", 1L, RiskLevel.L0_NORMAL, CommandType.GAMEPLAY, false));
        RiskSignalSamplingPolicy all = new RiskSignalSamplingPolicy(1.0, 1.0, 1.0);
        assertTrue(all.sample(1L, "0_3", 1L, RiskLevel.L0_NORMAL, CommandType.GAMEPLAY, false));
    }

    @Test
    public void forceOverridesRate() {
        RiskSignalSamplingPolicy none = RiskSignalSamplingPolicy.none();
        assertTrue("白名单 / 新号必须全采", none.sample(1L, "0_3", 1L, RiskLevel.L0_NORMAL,
                CommandType.GAMEPLAY, true));
    }

    @Test
    public void sameEventAlwaysGetsSameDecision() {
        RiskSignalSamplingPolicy policy = new RiskSignalSamplingPolicy(0.5, 1.0, 1.0);
        for (long ts = 0; ts < 100; ts++) {
            boolean first = policy.sample(42L, "0_3", ts, RiskLevel.L0_NORMAL, CommandType.GAMEPLAY, false);
            boolean again = policy.sample(42L, "0_3", ts, RiskLevel.L0_NORMAL, CommandType.GAMEPLAY, false);
            assertTrue("同一事件必须得到同一结论", first == again);
        }
    }

    @Test
    public void halfRateIsRoughlyHalf() {
        RiskSignalSamplingPolicy policy = new RiskSignalSamplingPolicy(0.5, 1.0, 1.0);
        int hit = 0;
        for (long ts = 0; ts < 10_000; ts++) {
            if (policy.sample(ts, "0_3", ts, RiskLevel.L0_NORMAL, CommandType.GAMEPLAY, false)) {
                hit++;
            }
        }
        assertTrue("命中率应接近 0.5：" + hit, hit > 4_500 && hit < 5_500);
    }

    @Test(expected = IllegalArgumentException.class)
    public void rateOutOfRangeIsRejected() {
        new RiskSignalSamplingPolicy(1.5, 1.0, 1.0);
    }
}
