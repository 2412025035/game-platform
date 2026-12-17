package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Set;

import org.junit.Test;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.Feature;
import com.zyd.game.risk.RiskLevel;

/** 模块级禁用：与档位门禁正交，空集放行，命中即拒。 */
public class RiskGateFeatureTest {

    @Test
    public void emptyInputsAllow() {
        assertTrue(RiskGate.featuresAllowed(Set.of(), Set.of(Feature.TRADE)));
        assertTrue(RiskGate.featuresAllowed(Set.of(Feature.TRADE), Set.of()));
        assertTrue(RiskGate.featuresAllowed(null, null));
    }

    @Test
    public void disjointAllows() {
        assertTrue(RiskGate.featuresAllowed(Set.of(Feature.TRADE), Set.of(Feature.MAIL)));
    }

    @Test
    public void overlapRejects() {
        assertFalse(RiskGate.featuresAllowed(Set.of(Feature.MAIL, Feature.REWARD), Set.of(Feature.REWARD)));
    }

    @Test
    public void banLevelStillAllowsUngatedModuleCheckToBeIndependent() {
        // 模块禁用与档位是两个独立判断：档位为 L0 时，模块禁用仍然生效。
        assertTrue(RiskGate.allows(RiskLevel.L0_NORMAL, CommandType.VALUE));
        assertFalse(RiskGate.featuresAllowed(Set.of(Feature.MAIL), Set.of(Feature.MAIL)));
    }
}
