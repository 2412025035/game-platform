package com.zyd.game.loginserver.zone;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ZoneRoute} 的显式可用性契约与客户端门槛比较（M2 终态）。
 */
class ZoneRouteTest {

    @Test
    void availableRouteRequiresPeerAndReleaseGroup() {
        assertThrows(IllegalArgumentException.class,
                () -> ZoneRoute.available(1, 11, "", "r1", 1L, "b-shell-1", "", 1L));
        assertThrows(IllegalArgumentException.class,
                () -> ZoneRoute.available(1, 11, "10.0.0.1:7101", "", 1L, "b-shell-1", "", 1L));

        ZoneRoute route = ZoneRoute.available(1, 11, "10.0.0.1:7101", "r1", 1L, "b-shell-1", "1.0.0", 3L);
        assertTrue(route.available());
        assertFalse(route.peerMissing());
        assertFalse(route.held());
        assertTrue(route.requiresClientGate());
    }

    @Test
    void unavailableAndHeldAreExplicitStatesNotSentinels() {
        ZoneRoute unavailable = ZoneRoute.unavailable(1, 11, 3L);
        assertFalse(unavailable.available());
        assertTrue(unavailable.peerMissing());
        assertFalse(unavailable.held());
        assertFalse(unavailable.requiresClientGate());

        ZoneRoute held = ZoneRoute.held(1, 11, "10.0.0.1:7101", "r1", 1L, "b-shell-1", "", 3L);
        assertTrue(held.held());
        assertFalse(held.available());
        assertTrue(held.peerMissing());
    }

    @Test
    void clientGateComparesAssetLexicographicallyAndVersionSemantically() {
        ZoneRoute route = ZoneRoute.available(1, 11, "10.0.0.1:7101", "r1", 1L,
                "b-shell-2026-12-24-abc", "1.10.0", 3L);

        assertTrue(route.clientSatisfiedBy("1.10.0", "b-shell-2026-12-24-abc"));
        assertTrue(route.clientSatisfiedBy("1.10.1", "b-shell-2027-01-01-xyz"));
        assertTrue(route.clientSatisfiedBy("2.0", "b-shell-2026-12-24-abc"));
        assertFalse(route.clientSatisfiedBy("1.9.9", "b-shell-2026-12-24-abc"),
                "语义化版本不能按字典序比较（1.9.9 < 1.10.0）");
        assertFalse(route.clientSatisfiedBy("1.10.0", "b-shell-2026-12-23-zzz"), "旧外壳 build 必须被挡");
        assertFalse(route.clientSatisfiedBy("1.10.0", null), "缺 clientAssetBuild 必须被挡");
        assertFalse(route.clientSatisfiedBy("h5-ddz-0.1", "b-shell-2026-12-24-abc"),
                "非语义化客户端版本在有最低版本要求时必须 fail-closed");
    }

    @Test
    void emptyMinVersionAllowsAnyClientVersionButNonEmptyAssetAlwaysRequired() {
        ZoneRoute route = ZoneRoute.available(1, 11, "10.0.0.1:7101", "r1", 1L, "b-shell-0", "", 3L);
        assertTrue(route.clientSatisfiedBy(null, "b-shell-0"));
        assertTrue(route.clientSatisfiedBy("anything", "b-shell-1"));
        assertFalse(route.clientSatisfiedBy("1.0.0", ""));
        assertFalse(route.clientSatisfiedBy("1.0.0", null));
        assertTrue(ClientVersionGate.satisfies("b-shell-0", "", null, null) == false,
                "空 minClientAsset 不得放行（fail-closed）");
    }
}