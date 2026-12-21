package com.zyd.game.loginserver.trust;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.testsupport.FakeRedisNode;
import com.zyd.game.risk.AccountTrustPolicy;
import com.zyd.game.risk.TrustTier;

/** 连续登录天数的累计、断档重置与档位评估。 */
class TrustStateServiceTest {

    private static final long ACCOUNT = 100;

    private final FakeRedisNode redis = new FakeRedisNode();
    private final MutableClock clock = new MutableClock();
    private final TrustStateService service =
            new TrustStateService(redis, new AccountTrustPolicy(3, 3), 3600, clock);

    @Test
    void consecutiveDaysAccumulateThenBecomeTrusted() {
        assertEquals(TrustTier.BASIC, service.record(ACCOUNT, true, 1));
        clock.nextDay();
        assertEquals(TrustTier.BASIC, service.record(ACCOUNT, true, 1));
        clock.nextDay();
        assertEquals(TrustTier.TRUSTED, service.record(ACCOUNT, true, 1));
        assertEquals(3, service.consecutiveDays(ACCOUNT));
    }

    @Test
    void sameDayDoesNotAccelerate() {
        service.record(ACCOUNT, true, 1);
        clock.nextDay();
        service.record(ACCOUNT, true, 1);
        assertEquals(2, service.consecutiveDays(ACCOUNT));
        // 同一天再次登录：天数不变。
        assertEquals(TrustTier.BASIC, service.record(ACCOUNT, true, 1));
        assertEquals(2, service.consecutiveDays(ACCOUNT));
    }

    @Test
    void gapResetsStreak() {
        service.record(ACCOUNT, true, 1);
        clock.skipDays(2);
        service.record(ACCOUNT, true, 1);
        assertEquals(1, service.consecutiveDays(ACCOUNT));
    }

    @Test
    void missingRealNameOrCrowdedDeviceStaysBasic() {
        clock.skipDays(5);
        assertEquals(TrustTier.BASIC, service.record(ACCOUNT, false, 1));
        assertEquals(TrustTier.BASIC, service.record(ACCOUNT, true, 0));
        assertEquals(TrustTier.BASIC, service.record(ACCOUNT, true, 4));
    }

    @Test
    void storageFailureReturnsNull() {
        FakeRedisNode broken = new FakeRedisNode() {
            @Override
            public String get(String key) {
                throw new IllegalStateException("redis unavailable");
            }
        };
        TrustStateService failing =
                new TrustStateService(broken, new AccountTrustPolicy(3, 3), 3600, clock);
        assertNull(failing.record(ACCOUNT, true, 1));
        assertEquals(0, failing.consecutiveDays(ACCOUNT));
    }

    /** 可推进日期的测试时钟。 */
    private static final class MutableClock extends Clock {
        private Instant now = Instant.parse("2026-12-18T00:00:00Z");

        void nextDay() {
            now = now.plusSeconds(24 * 3600);
        }

        void skipDays(int days) {
            now = now.plusSeconds(24L * 3600 * days);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
