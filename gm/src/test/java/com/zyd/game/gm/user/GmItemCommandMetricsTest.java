package com.zyd.game.gm.user;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class GmItemCommandMetricsTest {

    private static final class CountingStore implements GmItemCommandStore {

        private final Map<GmItemCommandStatus, Long> counts = new EnumMap<>(GmItemCommandStatus.class);

        private long oldestUnfinishedCreatedAtMs;

        @Override
        public Optional<GmItemCommand> find(String commandId) {
            return Optional.empty();
        }

        @Override
        public void insert(GmItemCommand command) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean confirmPreview(String commandId, String previewDigest, long nowMs) {
            return false;
        }

        @Override
        public boolean expirePreview(String commandId, long nowMs) {
            return false;
        }

        @Override
        public boolean claimForDispatch(String commandId, long nowMs, long leaseMs) {
            return false;
        }

        @Override
        public void finish(String commandId, GmItemCommandStatus status, String resultCode,
                           String resultDetail, long nowMs) {
            throw new UnsupportedOperationException();
        }

        @Override
        public List<GmItemCommand> findUnfinished(int limit) {
            return List.of();
        }

        @Override
        public long countByStatus(GmItemCommandStatus status) {
            return counts.getOrDefault(status, 0L);
        }

        @Override
        public long oldestUnfinishedCreatedAtMs() {
            return oldestUnfinishedCreatedAtMs;
        }
    }

    @Test
    void exposesStatusUnfinishedAndOldestWaitWithFiniteValues() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CountingStore store = new CountingStore();
        store.counts.put(GmItemCommandStatus.COMMITTED, 5L);
        store.counts.put(GmItemCommandStatus.ACCEPTED, 2L);
        store.counts.put(GmItemCommandStatus.UNKNOWN, 1L);
        AtomicLong clock = new AtomicLong(1_700_000_100_000L);
        store.oldestUnfinishedCreatedAtMs = 1_700_000_000_000L;

        new GmItemCommandMetrics(store, registry, clock::get);

        assertEquals(5.0, registry.get("gm.item.command.status")
                .tag("status", "COMMITTED").gauge().value(), 0.0);
        assertEquals(2.0, registry.get("gm.item.command.status")
                .tag("status", "ACCEPTED").gauge().value(), 0.0);
        assertEquals(0.0, registry.get("gm.item.command.status")
                .tag("status", "REJECTED").gauge().value(), 0.0);
        assertEquals(3.0, registry.get("gm.item.command.unfinished").gauge().value(), 0.0);
        assertEquals(100.0, registry.get("gm.item.command.oldest.unfinished.age").gauge().value(), 0.001);
    }

    @Test
    void noUnfinishedCommandsReportsZeroAge() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        CountingStore store = new CountingStore();
        store.oldestUnfinishedCreatedAtMs = 0L;

        new GmItemCommandMetrics(store, registry, () -> 1_700_000_100_000L);

        assertEquals(0.0, registry.get("gm.item.command.unfinished").gauge().value(), 0.0);
        assertEquals(0.0, registry.get("gm.item.command.oldest.unfinished.age").gauge().value(), 0.0);
    }
}
