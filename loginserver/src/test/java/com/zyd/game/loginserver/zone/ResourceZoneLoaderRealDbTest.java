package com.zyd.game.loginserver.zone;

import java.time.Clock;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.testsupport.LoginFixtureDatabase;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 对<b>真实资源库表结构</b>（平台测试夹具库）的目录集成用例：证明
 * {@link ResourceZoneLoader} 与 {@link JdbcControlPlaneRouteStore} 的 SQL 与真实表结构对得上。
 *
 * <p>夹具库固定写入 {@code zoneconfig / zoneunit / nodeconfig / game_unit_lease /
 * control_plane_unit_route}，不依赖部署方 {@code resource} 库里的具体区服数据。
 */
class ResourceZoneLoaderRealDbTest {

    private static ResourceZoneLoader loader;

    @BeforeAll
    static void setUp() {
        LoginFixtureDatabase.ConnectionInfo info = LoginFixtureDatabase.loadFromSystemProperties();
        LoginFixtureDatabase.prepare(info);
        String url = info.fixtureUrl();
        if (url.startsWith("jdbc:mysql:") && !url.contains("permitMysqlScheme")) {
            url = url + (url.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, info.user(), info.password());
        loader = new ResourceZoneLoader(dataSource, new JdbcControlPlaneRouteStore(dataSource));
    }

    @Test
    void readsTheRealDirectoryAndControlPlaneRouteSnapshot() {
        LoadedZones snapshot = loader.loadSnapshot(System.currentTimeMillis());
        List<LoginProperties.Zone> zones = snapshot.zones();

        assertFalse(zones.isEmpty(), "夹具库 zoneconfig 不应为空");
        assertTrue(snapshot.routeVersion() > 0, "控制面路由快照 routeVersion 必须 > 0");
        assertTrue(snapshot.ttlMs() > 0, "控制面路由快照 TTL 必须为正");
        for (LoginProperties.Zone zone : zones) {
            assertTrue(zone.zoneId() > 0, "zoneId 必须为正：" + zone);
            assertNotNull(zone.name(), "区服名不能为 null：" + zone);
            if (zone.hostPort() == null || zone.hostPort().isBlank()) {
                assertFalse(zone.open(), "没有地址的区服不能是可登录状态：" + zone);
            } else {
                assertTrue(zone.hostPort().contains(":"), "地址必须是 host:port：" + zone);
            }
            if (zone.open()) {
                assertTrue(zone.peer() != null && zone.peer().contains(":"),
                        "可登录区服必须有控制面路由 peer：" + zone);
            }
        }
        for (ZoneRoute route : snapshot.routes().values()) {
            assertTrue(route.zoneUnitId() > 0, "路由目标单元必须为正：" + route);
            assertTrue(route.available(), "夹具控制面路由快照应可用：" + route);
            assertFalse(route.peerMissing(), "控制面路由不能缺 peer：" + route);
            assertTrue(route.peer().contains(":"), "peer 必须是 host:port：" + route);
            assertFalse(route.releaseGroup().isBlank(), "releaseGroup 必填：" + route);
            assertFalse(route.minClientAsset().isBlank(), "minClientAsset 必填：" + route);
            assertTrue(route.routeVersion() > 0, "routeVersion 必须 > 0：" + route);
        }
    }

    @Test
    void cachedDirectoryServesTheSameContent() {
        ResourceZoneDirectory directory = ResourceZoneDirectory.of(loader, Clock.systemUTC(), 60_000L);

        List<LoginProperties.Zone> all = directory.all();
        assertFalse(all.isEmpty());
        for (LoginProperties.Zone zone : all) {
            Optional<LoginProperties.Zone> found = directory.find(zone.zoneId());
            assertTrue(found.isPresent());
            assertTrue(found.get().open() == zone.open());
        }
    }
}