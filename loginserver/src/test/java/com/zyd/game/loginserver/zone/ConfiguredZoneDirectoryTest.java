package com.zyd.game.loginserver.zone;

import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.LoginProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配置化区服目录：查找、开放过滤、重复 id 拒绝与显式 peer 路由。
 */
class ConfiguredZoneDirectoryTest {

    private static LoginProperties.Zone zone(int id, boolean open) {
        return new LoginProperties.Zone(id, id, "s" + id, "10.0.0.1:" + (7000 + id), open,
                "10.0.0.1:" + (7100 + id));
    }

    @Test
    void findsByIdAndFiltersOpen() {
        ConfiguredZoneDirectory directory = new ConfiguredZoneDirectory(
                List.of(zone(1, true), zone(2, false)));

        assertEquals(2, directory.all().size());
        assertTrue(directory.find(1).isPresent());
        assertTrue(directory.findOpen(1).isPresent());
        assertTrue(directory.findOpen(2).isEmpty(), "未开放的服不可登录");
        assertEquals(Optional.empty(), directory.find(99));
    }

    @Test
    void routeUsesExplicitPeerAndMissingPeerIsUnavailable() {
        ConfiguredZoneDirectory directory = new ConfiguredZoneDirectory(List.of(zone(1, true),
                new LoginProperties.Zone(2, 2, "s2", "10.0.0.1:7002", true, null)));

        ZoneRoute route = directory.route(1).orElseThrow();
        assertTrue(route.available());
        assertEquals("10.0.0.1:7101", route.peer());
        assertEquals(ConfiguredZoneDirectory.CONFIGURED_ROUTE_VERSION, directory.routeVersion());

        ZoneRoute missing = directory.route(2).orElseThrow();
        assertFalse(missing.available());
        assertTrue(missing.peerMissing());
    }

    @Test
    void rejectsDuplicateZoneId() {
        assertThrows(IllegalStateException.class,
                () -> new ConfiguredZoneDirectory(List.of(zone(1, true), zone(1, true))));
    }
}