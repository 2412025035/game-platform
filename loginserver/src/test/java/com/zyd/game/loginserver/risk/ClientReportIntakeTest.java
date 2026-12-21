package com.zyd.game.loginserver.risk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.testsupport.FakeRedisNode;
import com.zyd.game.risk.ClientReportValidator;

/**
 * 客户端上报受理：同一个 reportId 只收一次；时间戳不可信直接丢；存储故障 fail-open。
 */
class ClientReportIntakeTest {

    private final FakeRedisNode redis = new FakeRedisNode();

    private final ClientReportDeduper deduper = new ClientReportDeduper(redis, "game1");

    private final ClientReportIntake intake = new ClientReportIntake(
            new ClientReportValidator(60_000L), deduper);

    @Test
    void sameReportIdIsAcceptedOnlyOnce() {
        long now = 1_000_000L;
        assertTrue(intake.accept("report-0001", now, now));
        assertFalse(intake.accept("report-0001", now, now), "重发被去重");
        assertTrue(intake.accept("report-0002", now, now));
        assertEquals(1, deduper.duplicates());
    }

    @Test
    void dedupeWindowExpires() {
        long now = 1_000_000L;
        assertTrue(deduper.accept("report-0001"));
        redis.advanceSeconds(ClientReportDeduper.DEFAULT_WINDOW_SECONDS + 1);
        assertTrue(deduper.accept("report-0001"), "窗口过期后允许再次受理");
    }

    @Test
    void untrustedTimestampIsDropped() {
        long now = 1_000_000L;
        assertFalse(intake.accept("report-0001", now - 61_000L, now), "太旧");
        assertFalse(intake.accept("report-0001", now + 61_000L, now), "来自未来");
        assertFalse(intake.accept("report-0001", 0, now));
        assertTrue(intake.accept("report-0001", now - 59_000L, now));
    }

    @Test
    void malformedReportIdIsRejected() {
        assertFalse(deduper.accept(null));
        assertFalse(deduper.accept(""));
        assertFalse(deduper.accept("short"));
        assertFalse(deduper.accept("bad id with spaces"));
    }

    @Test
    void productsAreIsolated() {
        ClientReportDeduper other = new ClientReportDeduper(redis, "game2");
        assertTrue(deduper.accept("report-0001"));
        assertTrue(other.accept("report-0001"), "不同产品互不影响");
    }

    @Test
    void storageFailureFailsOpen() {
        FakeRedisNode broken = new FakeRedisNode() {
            @Override
            public boolean compareAndSet(String key, String expected, String newValue, int ttlSeconds) {
                throw new IllegalStateException("redis unavailable");
            }
        };
        ClientReportDeduper failing = new ClientReportDeduper(broken, "game1");
        assertTrue(failing.accept("report-0001"), "存储故障时接受，不丢数据");
        assertEquals(1, failing.failures());
    }
}
