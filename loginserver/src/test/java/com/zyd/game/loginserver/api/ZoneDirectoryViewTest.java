package com.zyd.game.loginserver.api;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.zone.ZoneRoute;
import com.zyd.game.rpc.account.UserRoleSummary;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.*;

class ZoneDirectoryViewTest {

    private final List<LoginProperties.Zone> zones = List.of(
            new LoginProperties.Zone(18, 18, "s18", "127.0.0.1:7018", true, "127.0.0.1:7118"),
            new LoginProperties.Zone(19, 19, "s19", "127.0.0.1:7019", true, "127.0.0.1:7119"));

    private static IntFunction<ZoneRoute> routes(String minClientAsset, String minClientVersion) {
        return zoneId -> ZoneRoute.available(zoneId, zoneId, "10.0.0.1:71" + zoneId, "default", 1L,
                minClientAsset, minClientVersion, 7L);
    }

    private static UserRoleSummary role(int zoneId, long loginMs) {
        return new UserRoleSummary(zoneId, zoneId * 10_000_000L + 1, loginMs, true, "role-" + zoneId);
    }

    @Test
    void selectsLatestPositiveLoginAndBreaksTiesByZone() {
        ZoneDirectoryView.LastLogin latest = ZoneDirectoryView.selectLastLogin(List.of(
                role(19, 2000L), role(18, 1000L), role(17, 0L)));
        assertEquals(new ZoneDirectoryView.LastLogin(19, 2000L), latest);

        ZoneDirectoryView.LastLogin tie = ZoneDirectoryView.selectLastLogin(List.of(
                role(19, 2000L), role(18, 2000L)));
        assertEquals(18, tie.zoneId());
        assertNull(ZoneDirectoryView.selectLastLogin(List.of(role(17, 0L))));
    }

    @Test
    void marksOriginalZoneAndEffectiveMergedUnit() {
        ZoneDirectoryView.LastLogin login = new ZoneDirectoryView.LastLogin(17, 1234L);
        ZoneDirectoryView direct = ZoneDirectoryView.from(zones,
                new ZoneDirectoryView.LastLogin(18, 1234L), ZoneDirectoryView.LAST_LOGIN_AVAILABLE,
                zoneId -> zoneId == 18 ? 18 : 0, "default", Set.of(), routes("", ""), null, null, 7L);
        assertTrue(direct.zones().get(0).lastLogin());
        assertFalse(direct.zones().get(1).lastLogin());
        assertEquals(7L, direct.routeVersion());

        ZoneDirectoryView merged = ZoneDirectoryView.from(zones, login,
                ZoneDirectoryView.LAST_LOGIN_AVAILABLE, zoneId -> zoneId == 17 ? 19 : 0,
                "default", Set.of(), routes("", ""), null, null, 7L);
        assertFalse(merged.zones().get(0).lastLogin());
        assertTrue(merged.zones().get(1).lastLogin());
        assertEquals(17, merged.lastLoginZoneId());
        assertEquals(1234L, merged.lastLoginAtMs());
    }

    @Test
    void registerFullZoneIsShownAsFullAndNotSelectable() {
        ZoneDirectoryView view = ZoneDirectoryView.from(zones, null,
                ZoneDirectoryView.LAST_LOGIN_NONE, zoneId -> 0,
                com.zyd.game.risk.RiskSnapshotKeys.DEFAULT_GROUP, Set.of(19), routes("", ""),
                null, null, 7L);

        assertEquals("OPEN", view.zones().get(0).state());
        assertTrue(view.zones().get(0).selectable());
        assertEquals("FULL", view.zones().get(1).state());
        assertFalse(view.zones().get(1).selectable());
    }

    @Test
    void clientGateShowsUpdateRequiredAndAppendsRouteFields() {
        ZoneDirectoryView view = ZoneDirectoryView.from(zones, null,
                ZoneDirectoryView.LAST_LOGIN_NONE, zoneId -> 0,
                com.zyd.game.risk.RiskSnapshotKeys.DEFAULT_GROUP, Set.of(),
                routes("b-shell-2026-12-24-abc", "1.2.0"), "1.1.0", "b-shell-2026-12-24-abc", 9L);

        assertFalse(view.zones().get(0).selectable());
        assertEquals("UPDATE_REQUIRED", view.zones().get(0).state());
        assertEquals("default", view.zones().get(0).releaseGroup());
        assertEquals("1.2.0", view.zones().get(0).minClientVersion());
        assertEquals("b-shell-2026-12-24-abc", view.zones().get(0).minClientAsset());

        ZoneDirectoryView ok = ZoneDirectoryView.from(zones, null,
                ZoneDirectoryView.LAST_LOGIN_NONE, zoneId -> 0,
                com.zyd.game.risk.RiskSnapshotKeys.DEFAULT_GROUP, Set.of(),
                routes("b-shell-2026-12-24-abc", "1.2.0"), "1.2.0", "b-shell-2026-12-24-abc", 9L);
        assertTrue(ok.zones().get(0).selectable());
        assertEquals("OPEN", ok.zones().get(0).state());
        assertEquals(9L, ok.routeVersion());
    }

    @Test
    void heldAndUnavailableRoutesAreShownNotSelectable() {
        IntFunction<ZoneRoute> lookup = zoneId -> zoneId == 18
                ? ZoneRoute.held(18, 18, "10.0.0.1:7118", "r1", 2L, "b-shell-1", "", 3L)
                : ZoneRoute.unavailable(19, 19, 3L);
        ZoneDirectoryView view = ZoneDirectoryView.from(zones, null,
                ZoneDirectoryView.LAST_LOGIN_NONE, zoneId -> 0,
                com.zyd.game.risk.RiskSnapshotKeys.DEFAULT_GROUP, Set.of(), lookup,
                "1.0.0", "b-shell-1", 3L);

        assertEquals("HELD", view.zones().get(0).state());
        assertFalse(view.zones().get(0).selectable());
        assertEquals("UNAVAILABLE", view.zones().get(1).state());
        assertFalse(view.zones().get(1).selectable());
    }

    @Test
    void unavailableAndNoneAreDistinct() {
        ZoneDirectoryView none = ZoneDirectoryView.from(zones, null,
                ZoneDirectoryView.LAST_LOGIN_NONE, zoneId -> 0, "default", Set.of(), routes("", ""),
                null, null, 7L);
        assertEquals(ZoneDirectoryView.LAST_LOGIN_NONE, none.lastLoginStatus());
        assertEquals(0, none.lastLoginZoneId());
        assertFalse(none.zones().get(0).lastLogin());

        ZoneDirectoryView unavailable = ZoneDirectoryView.from(zones, null,
                ZoneDirectoryView.LAST_LOGIN_UNAVAILABLE, zoneId -> 0, "default", Set.of(),
                routes("", ""), null, null, 7L);
        assertEquals(ZoneDirectoryView.LAST_LOGIN_UNAVAILABLE, unavailable.lastLoginStatus());
        assertEquals(0, unavailable.lastLoginAtMs());
    }
}