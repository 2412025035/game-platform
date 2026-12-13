package com.zyd.game.loginserver.zone;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.LoginProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 资源库目录的缓存语义：命中不查库、过期重查、刷新失败保留旧值、首次失败必须抛出。
 *
 * <p>用计数的加载器代替真实 JDBC：这里要断言的是「查了几次库」与「失败时的取舍」，
 * 真实 SQL 由集成环境覆盖。
 */
class ResourceZoneDirectoryTest {

    private static final class CountingLoader extends ResourceZoneLoader {
        private final AtomicLong calls = new AtomicLong();
        private int failures;
        private List<LoginProperties.Zone> zones;

        CountingLoader(List<LoginProperties.Zone> zones) {
            super(new com.zyd.game.jdbc.DriverManagerDataSource("jdbc:unused", "", ""));
            this.zones = zones;
        }

        @Override
        public LoadedZones loadSnapshot(long nowMs) {
            calls.incrementAndGet();
            if (failures > 0) {
                failures--;
                throw new IllegalStateException("库挂了");
            }
            java.util.Map<Integer, ZoneRoute> routes = new java.util.LinkedHashMap<>();
            for (LoginProperties.Zone zone : zones) {
                routes.put(zone.zoneId(), ZoneRoute.defaultPeer(zone.zoneId(), zone.zoneUnitId()));
            }
            return new LoadedZones(zones, routes);
        }
    }

    private static LoginProperties.Zone zone(int id, boolean open) {
        return new LoginProperties.Zone(id, id, "s" + id, "10.0.0.1:" + (7000 + id), open, null);
    }

    private final AtomicLong now = new AtomicLong(1_000L);

    @Test
    void cachesWithinRefreshWindow() {
        CountingLoader loader = new CountingLoader(List.of(zone(1, true)));
        ResourceZoneDirectory directory = new ResourceZoneDirectory(loader, now::get, 60_000L);

        assertTrue(directory.find(1).isPresent());
        assertTrue(directory.find(1).isPresent());
        assertEquals(1L, loader.calls.get(), "刷新窗口内不应重复查库");

        now.addAndGet(60_000L);
        assertTrue(directory.find(1).isPresent());
        assertEquals(2L, loader.calls.get(), "过期后必须重查");
    }

    @Test
    void keepsOldSnapshotWhenRefreshFails() {
        CountingLoader loader = new CountingLoader(List.of(zone(1, true)));
        ResourceZoneDirectory directory = new ResourceZoneDirectory(loader, now::get, 1_000L);
        assertTrue(directory.find(1).isPresent());

        loader.failures = 1;
        now.addAndGet(2_000L);
        assertTrue(directory.find(1).isPresent(), "刷新失败必须保留旧值，而不是让所有服消失");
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
