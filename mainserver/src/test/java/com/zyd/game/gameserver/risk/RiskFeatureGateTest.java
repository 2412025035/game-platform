package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.Set;

import org.junit.After;
import org.junit.Test;

import com.zyd.game.gameserver.user.User;
import com.zyd.game.risk.Feature;
import com.zyd.game.risk.RiskLevel;

/** 模块入口门禁与进程级快照：默认放行、禁用后拒绝、档位门禁、fail-open。 */
public class RiskFeatureGateTest {

    @After
    public void reset() {
        RiskRuntime.reset();
    }

    private static User user(long id) {
        return (User) Proxy.newProxyInstance(User.class.getClassLoader(), new Class<?>[]{User.class},
                (proxy, method, args) -> method.getName().equals("getId") ? id : null);
    }

    @Test
    public void defaultRuntimeAllows() {
        assertTrue(RiskFeatureGate.allows(user(1L), Feature.MAIL));
        assertTrue(RiskFeatureGate.allows(user(1L), Feature.TRADE));
    }

    @Test
    public void disabledModuleRejects() {
        RiskRuntime.updateDisabledFeatures(Set.of(Feature.MAIL));
        assertFalse(RiskFeatureGate.allows(user(1L), Feature.MAIL));
        assertTrue("未禁用的模块不受影响", RiskFeatureGate.allows(user(1L), Feature.TRADE));
    }

    @Test
    public void highRiskLevelRejects() {
        RiskRuntime.installLevelLookup(userId -> RiskLevel.L3_RESTRICT_FEATURE);
        assertFalse(RiskFeatureGate.allows(user(1L), Feature.MAIL));
    }

    @Test
    public void nullInputsAllow() {
        RiskRuntime.updateDisabledFeatures(Set.of(Feature.MAIL));
        assertTrue(RiskFeatureGate.allows(null, Feature.MAIL));
        assertTrue(RiskFeatureGate.allows(user(1L), null));
    }

    @Test
    public void lookupFailureFailsOpen() {
        RiskRuntime.installLevelLookup(userId -> {
            throw new IllegalStateException("cache down");
        });
        assertTrue(RiskFeatureGate.allows(user(1L), Feature.MAIL));
    }
}
