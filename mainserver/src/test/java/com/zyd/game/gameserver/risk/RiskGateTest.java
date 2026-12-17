package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.RiskLevel;

/** 门禁策略：各类型在各档位的放行/拒绝，以及 fail-open。 */
public class RiskGateTest {

    @Test
    public void normalLevelAllowsEverything() {
        for (CommandType type : CommandType.values()) {
            assertTrue(type.toString(), RiskGate.allows(RiskLevel.L0_NORMAL, type));
        }
    }

    @Test
    public void valueIsGatedFromRestrict() {
        assertTrue(RiskGate.allows(RiskLevel.L2_THROTTLE, CommandType.VALUE));
        assertFalse(RiskGate.allows(RiskLevel.L3_RESTRICT_FEATURE, CommandType.VALUE));
        assertFalse(RiskGate.allows(RiskLevel.L6_BAN, CommandType.VALUE));
    }

    @Test
    public void socialIsGatedFromChallenge() {
        assertTrue(RiskGate.allows(RiskLevel.L3_RESTRICT_FEATURE, CommandType.SOCIAL));
        assertFalse(RiskGate.allows(RiskLevel.L4_CHALLENGE, CommandType.SOCIAL));
    }

    @Test
    public void gameplayAndReadAreNeverGated() {
        for (RiskLevel level : RiskLevel.values()) {
            assertTrue("玩法永不拦", RiskGate.allows(level, CommandType.GAMEPLAY));
            assertTrue("查询永不拦", RiskGate.allows(level, CommandType.READ));
            assertTrue("会话永不拦", RiskGate.allows(level, CommandType.SESSION));
        }
    }

    @Test
    public void throttlingOnlyForThrottledTypesFromL2() {
        assertFalse(RiskGate.shouldThrottle(RiskLevel.L0_NORMAL, CommandType.GAMEPLAY));
        assertFalse(RiskGate.shouldThrottle(RiskLevel.L1_OBSERVE, CommandType.GAMEPLAY));
        assertTrue(RiskGate.shouldThrottle(RiskLevel.L2_THROTTLE, CommandType.GAMEPLAY));
        assertTrue(RiskGate.shouldThrottle(RiskLevel.L2_THROTTLE, CommandType.VALUE));
        assertFalse("查询指令不限频", RiskGate.shouldThrottle(RiskLevel.L6_BAN, CommandType.READ));
        assertFalse("会话指令不限频", RiskGate.shouldThrottle(RiskLevel.L6_BAN, CommandType.SESSION));
    }

    @Test
    public void unknownInputsFailOpen() {
        assertTrue(RiskGate.allows(null, CommandType.VALUE));
        assertTrue(RiskGate.allows(RiskLevel.L6_BAN, null));
        assertFalse(RiskGate.shouldThrottle(null, CommandType.VALUE));
        assertFalse(RiskGate.shouldThrottle(RiskLevel.L6_BAN, null));
    }
}
