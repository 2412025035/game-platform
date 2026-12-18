package com.zyd.game.loginserver.api;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.rpc.account.UserRoleSummary;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ZoneDirectoryViewTest {

    private final List<LoginProperties.Zone> zones = List.of(
            new LoginProperties.Zone(18, 18, "s18", "127.0.0.1:7018", true, null),
            new LoginProperties.Zone(19, 19, "s19", "127.0.0.1:7019", true, null));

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
                zoneId -> zoneId == 18 ? 18 : 0);
        assertTrue(direct.zones().get(0).lastLogin());
        assertFalse(direct.zones().get(1).lastLogin());

        ZoneDirectoryView merged = ZoneDirectoryView.from(zones, login,
                ZoneDirectoryView.LAST_LOGIN_AVAILABLE, zoneId -> zoneId == 17 ? 19 : 0);
        assertFalse(merged.zones().get(0).lastLogin());
        assertTrue(merged.zones().get(1).lastLogin());
        assertEquals(17, merged.lastLoginZoneId());
        assertEquals(1234L, merged.lastLoginAtMs());
    }

    @Test
    void unavailableAndNoneAreDistinct() {
        ZoneDirectoryView none = ZoneDirectoryView.from(zones);
        assertEquals(ZoneDirectoryView.LAST_LOGIN_NONE, none.lastLoginStatus());
        assertEquals(0, none.lastLoginZoneId());
        assertFalse(none.zones().get(0).lastLogin());

        ZoneDirectoryView unavailable = ZoneDirectoryView.from(zones, null,
                ZoneDirectoryView.LAST_LOGIN_UNAVAILABLE);
        assertEquals(ZoneDirectoryView.LAST_LOGIN_UNAVAILABLE, unavailable.lastLoginStatus());
        assertEquals(0, unavailable.lastLoginAtMs());
    }

    private static UserRoleSummary role(int zoneId, long loginMs) {
        return new UserRoleSummary(zoneId, zoneId * 10_000_000L + 1, loginMs, true, "role-" + zoneId);
    }
}
