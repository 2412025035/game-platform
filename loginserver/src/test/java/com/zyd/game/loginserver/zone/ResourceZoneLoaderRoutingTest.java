package com.zyd.game.loginserver.zone;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.zyd.game.misc.zone.ZoneDirectoryException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 合服路由规则：多级单元链、缺 peer 与环。真实 SQL 由 ResourceZoneLoaderRealDbTest 覆盖。 */
class ResourceZoneLoaderRoutingTest {

    @Test
    void oldZoneFollowsUnitChainToFinalPeer() {
        var first = new MergeRouteIndex.Merge(List.of(17), 18, List.of(17));
        var second = new MergeRouteIndex.Merge(List.of(18), 20, List.of(18));

        Map<Integer, ZoneRoute> routes = MergeRouteIndex.build(List.of(first, second),
                Map.of(18, "peer18:16210", 20, "peer20:16220"));

        ZoneRoute route17 = routes.get(17);
        assertEquals(20, route17.zoneUnitId());
        assertEquals("peer20:16220", route17.peer());
        ZoneRoute route18 = routes.get(18);
        assertEquals(20, route18.zoneUnitId());
        assertEquals("peer20:16220", route18.peer());
    }

    @Test
    void missingPeerIsExplicitlyUnavailable() {
        var merge = new MergeRouteIndex.Merge(List.of(), 18, List.of(17));

        Map<Integer, ZoneRoute> routes = MergeRouteIndex.build(List.of(merge), Map.of());

        assertTrue(routes.get(17).peerMissing());
    }

    @Test
    void cyclicMergeChainFailsLoudly() {
        var a = new MergeRouteIndex.Merge(List.of(17), 18, List.of());
        var b = new MergeRouteIndex.Merge(List.of(18), 17, List.of(18));

        assertThrows(ZoneDirectoryException.class, () -> MergeRouteIndex.build(List.of(a, b), Map.of()));
    }
}
