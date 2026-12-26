package com.zyd.game.loginserver.audit;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GroupMetricsTest {

    @Test
    void rollingWindowDropsExpiredBuckets() {
        MutableClock clock = new MutableClock(0L);
        GroupMetrics metrics = new GroupMetrics(clock, 1_000L, 3);

        metrics.recordZoneListOk("canary-a");
        metrics.recordChooseOk("canary-a");

        // t=2500：窗口覆盖 epoch 0..2，仍能看到 t=0 的计数
        clock.set(2_500L);
        GroupMetrics.Snapshot within = metrics.snapshot();
        assertEquals(1, within.loginGroups().size());
        assertEquals(1L, byGroup(within, "canary-a").zoneListTotal());
        assertEquals(1L, byGroup(within, "canary-a").chooseOk());

        // t=3000：窗口只覆盖 epoch 1..3，t=0 的桶滚出窗口
        clock.set(3_000L);
        assertTrue(metrics.snapshot().loginGroups().isEmpty());
    }

    @Test
    void groupsByCanaryGroupAndReasonWithRates() {
        MutableClock clock = new MutableClock(10_000L);
        GroupMetrics metrics = new GroupMetrics(clock, 60_000L, 5);

        metrics.recordZoneListOk("default");
        metrics.recordZoneListFailed("canary-a");
        metrics.recordChooseOk("canary-a");
        metrics.recordChooseRejected("canary-a", "ZONE_CANARY_HIDDEN");
        metrics.recordChooseRejected("canary-a", "ZONE_CANARY_HIDDEN");
        metrics.recordChooseFailed("canary-a", "IllegalStateException");
        metrics.recordChooseRejected("default", "ZONE_PEER_UNAVAILABLE");

        GroupMetrics.Snapshot snapshot = metrics.snapshot();
        assertEquals(300, snapshot.windowSeconds());

        GroupMetrics.LoginGroupMetrics canary = byGroup(snapshot, "canary-a");
        assertEquals(1L, canary.zoneListTotal());
        assertEquals(1L, canary.zoneListFailed());
        assertEquals(1.0, canary.zoneListFailureRate(), 1e-9);
        assertEquals(4L, canary.chooseTotal());
        assertEquals(1L, canary.chooseOk());
        assertEquals(2L, canary.chooseRejected());
        assertEquals(1L, canary.chooseFailed());
        assertEquals(0.75, canary.chooseFailureRate(), 1e-9);
        assertEquals(2L, canary.rejectedReasons().get("ZONE_CANARY_HIDDEN"));
        assertEquals(1L, canary.failedReasons().get("IllegalStateException"));

        GroupMetrics.LoginGroupMetrics defaults = byGroup(snapshot, "default");
        assertEquals(1L, defaults.zoneListTotal());
        assertEquals(0L, defaults.zoneListFailed());
        assertEquals(1L, defaults.chooseRejected());
        assertEquals("ZONE_PEER_UNAVAILABLE", defaults.rejectedReasons().keySet().iterator().next());
    }

    @Test
    void clientReportsAggregateByGroupAndShellBuild() {
        MutableClock clock = new MutableClock(1_000L);
        GroupMetrics metrics = new GroupMetrics(clock, 60_000L, 5);
        Map<String, Long> counters = new HashMap<>();
        counters.put("h5_update_failures", 2L);
        counters.put("h5_update_rollbacks", 1L);
        // 未登记指标与负值应被内部第二道防线忽略
        counters.put("evil_counter", 99L);
        counters.put("h5_update_unchanged", -3L);
        Map<String, String> appBuilds = Map.of("doudizhu", "b-ddz-1");

        metrics.recordClientReport("canary-a", "canary-a", "b-shell-1", counters, appBuilds, "failure");
        metrics.recordClientReport("canary-a", "canary-a", "b-shell-1", counters, appBuilds, "healthy");
        metrics.recordClientReport("canary-a", "canary-a", "b-shell-2", counters, appBuilds, "healthy");

        GroupMetrics.Snapshot snapshot = metrics.snapshot();
        assertEquals(2, snapshot.clientMetrics().size());
        GroupMetrics.ClientGroupMetrics first = snapshot.clientMetrics().stream()
                .filter(row -> row.shellBuildId().equals("b-shell-1")).findFirst().orElseThrow();
        assertEquals("canary-a", first.canaryGroup());
        assertEquals("canary-a", first.assetGroup());
        assertEquals(2L, first.reports());
        assertEquals(4L, first.counters().get("h5_update_failures"));
        assertEquals(2L, first.counters().get("h5_update_rollbacks"));
        assertFalse(first.counters().containsKey("evil_counter"));
        assertFalse(first.counters().containsKey("h5_update_unchanged"));
        assertEquals(1L, first.scenarios().get("failure"));
        assertEquals(1L, first.scenarios().get("healthy"));
        assertEquals("b-ddz-1", first.appBuildIds().get("doudizhu"));
    }

    @Test
    void concurrentCountingIsAccurate() throws Exception {
        MutableClock clock = new MutableClock(5_000L);
        GroupMetrics metrics = new GroupMetrics(clock, 60_000L, 5);
        int threads = 8;
        int perThread = 1_500;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            pool.execute(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        metrics.recordChooseOk("canary-a");
                        metrics.recordChooseRejected("canary-a", "ZONE_CANARY_HIDDEN");
                        metrics.recordClientReport("canary-a", "canary-a", "b-s", Map.of("h5_update_failures", 1L),
                                Map.of("doudizhu", "b-d"), "healthy");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS));
        pool.shutdownNow();

        long expected = (long) threads * perThread;
        GroupMetrics.Snapshot snapshot = metrics.snapshot();
        GroupMetrics.LoginGroupMetrics group = byGroup(snapshot, "canary-a");
        assertEquals(expected * 2, group.chooseTotal());
        assertEquals(expected, group.chooseOk());
        assertEquals(expected, group.chooseRejected());
        assertEquals(expected, group.rejectedReasons().get("ZONE_CANARY_HIDDEN"));
        assertEquals(1, snapshot.clientMetrics().size());
        assertEquals(expected, snapshot.clientMetrics().get(0).reports());
        assertEquals(expected, snapshot.clientMetrics().get(0).counters().get("h5_update_failures"));
    }

    private static GroupMetrics.LoginGroupMetrics byGroup(GroupMetrics.Snapshot snapshot, String group) {
        return snapshot.loginGroups().stream()
                .filter(row -> row.canaryGroup().equals(group))
                .findFirst()
                .orElseThrow(() -> new AssertionError("缺少分组：" + group));
    }

    /** 可推进的时钟（窗口滚动用例）。 */
    private static final class MutableClock extends Clock {
        private final AtomicLong millis;

        private MutableClock(long start) {
            this.millis = new AtomicLong(start);
        }

        private void set(long value) {
            millis.set(value);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public long millis() {
            return millis.get();
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis.get());
        }
    }
}
