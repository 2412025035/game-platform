package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.List;

import org.junit.After;
import org.junit.Test;
import com.zyd.game.risk.Feature;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskWhitelist;
import com.zyd.game.risk.WhitelistEntry;
import com.zyd.game.risk.WhitelistTargetType;

/** 进程级快照：默认值、整体替换、白名单、重置。 */
public class RiskRuntimeTest {

    @After
    public void reset() {
        RiskRuntime.reset();
    }

    @Test
    public void defaultsArePermissive() {
        assertEquals(RiskLevel.L0_NORMAL, RiskRuntime.levelOf(1L));
        assertTrue(RiskRuntime.disabledFeatures().isEmpty());
        assertEquals(RiskWhitelist.EMPTY, RiskRuntime.whitelist());
    }

    @Test
    public void replacesSnapshots() {
        RiskRuntime.installLevelLookup(userId -> userId == 7L ? RiskLevel.L3_RESTRICT_FEATURE : RiskLevel.L0_NORMAL);
        assertEquals(RiskLevel.L3_RESTRICT_FEATURE, RiskRuntime.levelOf(7L));
        assertEquals(RiskLevel.L0_NORMAL, RiskRuntime.levelOf(8L));

        RiskRuntime.updateDisabledFeatures(java.util.Set.of(Feature.MAIL));
        assertTrue(RiskRuntime.disabledFeatures().contains(Feature.MAIL));

        RiskWhitelist whitelist = new RiskWhitelist(List.of(
                new WhitelistEntry(WhitelistTargetType.ACCOUNT_ID, "1", "bench", 0L, "t", "r")));
        RiskRuntime.updateWhitelist(whitelist);
        assertEquals(1, RiskRuntime.whitelist().size());
    }

    @Test
    public void nullsFallBackToDefaults() {
        RiskRuntime.installLevelLookup(userId -> RiskLevel.L6_BAN);
        RiskRuntime.installLevelLookup(null);
        assertEquals(RiskLevel.L0_NORMAL, RiskRuntime.levelOf(1L));

        RiskRuntime.updateDisabledFeatures(null);
        assertTrue(RiskRuntime.disabledFeatures().isEmpty());
        RiskRuntime.updateWhitelist(null);
        assertEquals(RiskWhitelist.EMPTY, RiskRuntime.whitelist());
    }
}
