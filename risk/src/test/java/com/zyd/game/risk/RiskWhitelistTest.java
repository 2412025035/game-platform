package com.zyd.game.risk;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.Test;
import com.zyd.game.risk.RiskWhitelist;
import com.zyd.game.risk.WhitelistEntry;
import com.zyd.game.risk.WhitelistTargetType;

/**
 * 白名单：只免限制、环境隔离、过期、各维度匹配。
 */
public class RiskWhitelistTest {

    private static final long NOW = 1_000_000L;

    private static WhitelistEntry entry(WhitelistTargetType type, String value, String env, long expireAt) {
        return new WhitelistEntry(type, value, env, expireAt, "tester", "bench");
    }

    @Test
    public void matchesAccountInSameEnvironmentBeforeExpiry() {
        RiskWhitelist whitelist = new RiskWhitelist(List.of(
                entry(WhitelistTargetType.ACCOUNT_ID, "42", "bench", NOW + 1000)));
        assertTrue(whitelist.hit(Map.of(WhitelistTargetType.ACCOUNT_ID, "42"), "bench", NOW));
    }

    @Test
    public void doesNotMatchInAnotherEnvironment() {
        RiskWhitelist whitelist = new RiskWhitelist(List.of(
                entry(WhitelistTargetType.ACCOUNT_ID, "42", "bench", NOW + 1000)));
        assertFalse("生产环境不能命中压测白名单",
                whitelist.hit(Map.of(WhitelistTargetType.ACCOUNT_ID, "42"), "prod", NOW));
    }

    @Test
    public void expires() {
        RiskWhitelist whitelist = new RiskWhitelist(List.of(
                entry(WhitelistTargetType.ACCOUNT_ID, "42", "bench", NOW)));
        assertFalse("到点即失效", whitelist.hit(Map.of(WhitelistTargetType.ACCOUNT_ID, "42"), "bench", NOW));
    }

    @Test
    public void ipSegmentUsesPrefixMatch() {
        RiskWhitelist whitelist = new RiskWhitelist(List.of(
                entry(WhitelistTargetType.IP_SEGMENT, "10.0.0.", "bench", 0L)));
        assertTrue(whitelist.hit(Map.of(WhitelistTargetType.IP_SEGMENT, "10.0.0.15"), "bench", NOW));
        assertFalse(whitelist.hit(Map.of(WhitelistTargetType.IP_SEGMENT, "10.0.1.15"), "bench", NOW));
    }

    @Test
    public void emptyTargetsNeverMatch() {
        RiskWhitelist whitelist = new RiskWhitelist(List.of(
                entry(WhitelistTargetType.ACCOUNT_ID, "42", "bench", 0L)));
        assertFalse(whitelist.hit(Map.of(), "bench", NOW));
    }
}
