package com.zyd.game.loginserver.zone;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.LoginProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 资源库目录的缓存语义：命中不查库、过期重查、刷新失败保留旧值、首次失败必须抛出，
 * 以及 M2 终态的关键语义——快照超 TTL 后所有路由 fail-closed，不回落任何静态 peer。
 */
class ResourceZoneDirectoryTest {

    private static final class CountingLoader extends ResourceZoneLoader {
        private final AtomicLong calls = new AtomicLong();
        private int failures;
        private final List<LoginProperties.Zone> zones;
        private long ttlMs = 180_000L;
        private long routeVersion = 3L;

        CountingLoader(List<LoginProperties.Zone> zones) {
            super(new com.zyd.game.jdbc.DriverManagerDataSource("jdbc:unused", "", ""),
                    loadedAtMs -> {
                        throw new IllegalStateException("CountingLoader 覆盖 loadSnapshot，不读路由表");
                    });
            this.zones = zones;
        }

        @Override
        public LoadedZones loadSnapshot(long nowMs) {
            calls.incrementAndGet();
            if (failures > 0) {
                failures--;
                throw new IllegalStateException("库挂了");
            }
            Map<Integer, ZoneRoute> routes = new LinkedHashMap<>();
            for (LoginProperties.Zone zone : zones) {
                routes.put(zone.zoneId(), ZoneRoute.available(zone.zoneId(), zone.zoneUnitId(),
                        "10.0.0.1:" + (7100 + zone.zoneId()), "default", 1L, "b-shell-1", "",
                        routeVersion));
            }
            return new LoadedZones(zones, routes, Set.of(), routeVersion, ttlMs);
        }
    }

    private static LoginProperties.Zone zone(int id, boolean open) {
        return new LoginProperties.Zone(id, id, "s" + id, "10.0.0.1:" + (7000 + id), open,
                "10.0.0.1:" + (7100 + id));
    }

    private final AtomicLong now = new AtomicLong(1_000L);

    @Test
    void cachesWithinRefreshWindow() {
        CountingLoader loader = new CountingLoader(List.of(zone(1, true)));
        ResourceZoneDirectory directory = new ResourceZoneDirectory(loader, now::get, 60_000L);

        assertTrue(directory.find(1).isPresent());
        assertTrue(directory.find(1).isPresent());
        assertEquals(1L, loader.calls.get(), "刷新窗口内不应重复查库");
        assertEquals(3L, directory.routeVersion());

        now.addAndGet(60_000L);
        assertTrue(directory.find(1).isPresent());
        assertEquals(2L, loader.calls.get(), "过期后必须重查");
    }

    @Test
    void keepsOldSnapshotWhenRefreshFailsBeforeTtl() {
        CountingLoader loader = new CountingLoader(List.of(zone(1, true)));
        ResourceZoneDirectory directory = new ResourceZoneDirectory(loader, now::get, 1_000L);
        assertTrue(directory.find(1).isPresent());

        loader.failures = 1;
        now.addAndGet(2_000L);
        assertTrue(directory.find(1).isPresent(), "刷新失败在 TTL 内必须保留旧值，而不是让所有服消失");
        assertTrue(directory.route(1).orElseThrow().available());
        assertTrue(directory.allRoutesHavePeers());
    }

    @Test
    void expiredSnapshotFailsClosedAndNeverFallsBack() {
        CountingLoader loader = new CountingLoader(List.of(zone(1, true)));
        loader.ttlMs = 5_000L;
        ResourceZoneDirectory directory = new ResourceZoneDirectory(loader, now::get, 1_000L);
        assertTrue(directory.route(1).orElseThrow().available());

        // 刷新一直失败：TTL 内旧值可用，超 TTL 后所有路由显式不可用（不回落静态 peer）
        loader.failures = 100;
        now.set(2_000L);
        assertTrue(directory.route(1).orElseThrow().available());

        now.set(7_000L);
        ZoneRoute expired = directory.route(1).orElseThrow();
        assertFalse(expired.available());
        assertTrue(expired.peerMissing());
        assertFalse(directory.allRoutesHavePeers(), "快照超 TTL 后 allRoutesHavePeers 必须为 false");
        assertTrue(directory.find(1).isPresent(), "展示列表仍在，但选区服不可用");
    }

    @Test
    void firstLoadFailurePropagates() {
        CountingLoader loader = new CountingLoader(List.of());
        loader.failures = 1;
        ResourceZoneDirectory directory = new ResourceZoneDirectory(loader, now::get, 1_000L);

        assertThrows(IllegalStateException.class, directory::all, "没有旧值时不能静默返回空目录");
    }

    @Test
    void rejectsNonPositiveRefreshInterval() {
        CountingLoader loader = new CountingLoader(List.of());
        assertThrows(IllegalArgumentException.class,
                () -> new ResourceZoneDirectory(loader, now::get, 0L));
    }
}