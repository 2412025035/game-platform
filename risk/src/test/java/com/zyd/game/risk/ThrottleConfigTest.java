package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.Map;

import org.junit.Test;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.ThrottleConfig;
import com.zyd.game.risk.ThrottleRule;

/** 限频配置：规则查找、兜底、档位衰减、非法参数。 */
public class ThrottleConfigTest {

    @Test
    public void ruleForFallsBackToDefault() {
        ThrottleRule march = new ThrottleRule(10, 5.0);
        ThrottleRule fallback = new ThrottleRule(1, 1.0);
        ThrottleConfig config = new ThrottleConfig(Map.of("march", march), fallback, null);

        assertEquals(march, config.ruleFor("march"));
        assertEquals("未配置的指令用兜底", fallback, config.ruleFor("unknown"));
    }

    @Test
    public void ruleForReturnsNullWhenNoDefault() {
        ThrottleConfig config = ThrottleConfig.disabled();
        assertNull("未知指令不限频", config.ruleFor("march"));
    }

    @Test
    public void defaultDecayTightensWithRisk() {
        ThrottleConfig config = ThrottleConfig.disabled();
        assertEquals(1.0, config.decayFactor(RiskLevel.L0_NORMAL), 0.0001);
        assertEquals(0.5, config.decayFactor(RiskLevel.L2_THROTTLE), 0.0001);
        assertTrue("风险越高额度越低",
                config.decayFactor(RiskLevel.L4_CHALLENGE) < config.decayFactor(RiskLevel.L2_THROTTLE));
    }

    @Test
    public void rejectsFactorOutOfRange() {
        assertThrows(IllegalArgumentException.class,
                () -> new ThrottleConfig(Map.of(), null, Map.of(RiskLevel.L2_THROTTLE, 1.5)));
        assertThrows(IllegalArgumentException.class,
                () -> new ThrottleConfig(Map.of(), null, Map.of(RiskLevel.L2_THROTTLE, 0.0)));
    }
}
