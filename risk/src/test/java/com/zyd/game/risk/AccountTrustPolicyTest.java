package com.zyd.game.risk;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** 信任策略的三项条件与边界。 */
public class AccountTrustPolicyTest {

    private final AccountTrustPolicy policy = new AccountTrustPolicy(3, 3);

    @Test
    public void allConditionsMetIsTrusted() {
        assertEquals(TrustTier.TRUSTED, policy.evaluate(true, 3, 1));
    }

    @Test
    public void missingAnyConditionIsBasic() {
        assertEquals(TrustTier.BASIC, policy.evaluate(false, 3, 1));
        assertEquals(TrustTier.BASIC, policy.evaluate(true, 2, 1));
        assertEquals(TrustTier.BASIC, policy.evaluate(true, 3, 0));
        assertEquals(TrustTier.BASIC, policy.evaluate(true, 3, 4));
    }

    @Test
    public void deviceLimitIsInclusive() {
        assertEquals(TrustTier.TRUSTED, policy.evaluate(true, 10, 3));
        assertEquals(TrustTier.BASIC, policy.evaluate(true, 10, 3 + 1));
    }

    @Test
    public void defaultsAreConservative() {
        AccountTrustPolicy defaults = AccountTrustPolicy.defaults();
        assertEquals(3, defaults.minConsecutiveDays());
        assertEquals(3, defaults.maxAccountsPerDevice());
        assertEquals(TrustTier.BASIC, defaults.evaluate(true, 0, 1));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonPositiveDayThreshold() {
        new AccountTrustPolicy(0, 3);
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsNonPositiveDeviceLimit() {
        new AccountTrustPolicy(3, 0);
    }
}
