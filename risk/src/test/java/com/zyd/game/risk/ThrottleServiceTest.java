package com.zyd.game.risk;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.Test;
import com.zyd.game.risk.CommandThrottle;
import com.zyd.game.risk.RiskLevel;
import com.zyd.game.risk.RiskWhitelist;
import com.zyd.game.risk.ThrottleConfig;
import com.zyd.game.risk.ThrottleRule;
import com.zyd.game.risk.ThrottleService;
import com.zyd.game.risk.WhitelistEntry;
import com.zyd.game.risk.WhitelistTargetType;

/**
 * 限频决策：档位门限、白名单、衰减、fail-open、未知指令放行。
 */
public class ThrottleServiceTest {

    private final AtomicLong nowNanos = new AtomicLong(0L);
    private final AtomicLong nowMillis = new AtomicLong(1_000_000L);

    private ThrottleService service(RiskLevel level, RiskWhitelist whitelist, ThrottleConfig config) {
        CommandThrottle throttle = new CommandThrottle(100, nowNanos::get);
        return new ThrottleService(throttle, config, userId -> level, () -> whitelist, "bench",
                nowMillis::get);
    }

    private static ThrottleConfig oneRule(int capacity, double refill) {
        return new ThrottleConfig(Map.of("march", new ThrottleRule(capacity, refill)), null, null);
    }

    @Test
    public void normalLevelIsNeverThrottled() {
        ThrottleService service = service(RiskLevel.L0_NORMAL, RiskWhitelist.EMPTY, oneRule(1, 1.0));
        for (int i = 0; i < 100; i++) {
            assertTrue(service.check(1L, "march", Map.of()));
        }
    }

    @Test
    public void throttledLevelEventuallyBlocks() {
        ThrottleService service = service(RiskLevel.L2_THROTTLE, RiskWhitelist.EMPTY, oneRule(2, 1.0));
        // L2 衰减 0.5：容量 2*0.5=1 → 只放行一次。
        assertTrue(service.check(1L, "march", Map.of()));
        assertFalse(service.check(1L, "march", Map.of()));
    }

    @Test
    public void whitelistBypassesThrottle() {
        RiskWhitelist whitelist = new RiskWhitelist(List.of(
                new WhitelistEntry(WhitelistTargetType.ACCOUNT_ID, "7", "bench", 0L, "tester", "bench")));
        ThrottleService service = service(RiskLevel.L6_BAN, whitelist, oneRule(1, 1.0));
        Map<WhitelistTargetType, String> targets = Map.of(WhitelistTargetType.ACCOUNT_ID, "7");
        for (int i = 0; i < 100; i++) {
            assertTrue("白名单命中时即使高风控档也放行", service.check(1L, "march", targets));
        }
    }

    @Test
    public void whitelistInOtherEnvironmentDoesNotBypass() {
        RiskWhitelist whitelist = new RiskWhitelist(List.of(
                new WhitelistEntry(WhitelistTargetType.ACCOUNT_ID, "7", "prod", 0L, "tester", "vip")));
        ThrottleService service = service(RiskLevel.L2_THROTTLE, whitelist, oneRule(1, 1.0));
        Map<WhitelistTargetType, String> targets = Map.of(WhitelistTargetType.ACCOUNT_ID, "7");
        assertTrue(service.check(1L, "march", targets));
        assertFalse("别的环境的白名单不能免限频", service.check(1L, "march", targets));
    }

    @Test
    public void unknownCommandPasses() {
        ThrottleService service = service(RiskLevel.L6_BAN, RiskWhitelist.EMPTY, ThrottleConfig.disabled());
        assertTrue(service.check(1L, "not-configured", Map.of()));
    }

    @Test
    public void levelSourceFailureFailsOpen() {
        CommandThrottle throttle = new CommandThrottle(10, nowNanos::get);
        ThrottleService service = new ThrottleService(throttle, oneRule(1, 1.0), userId -> {
            throw new IllegalStateException("cache down");
        }, () -> RiskWhitelist.EMPTY, "bench", nowMillis::get);
        assertTrue("档位读取失败必须放行", service.check(1L, "march", Map.of()));
    }
}
