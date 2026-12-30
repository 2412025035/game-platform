package com.zyd.game.loginserver.zone;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.zyd.game.misc.zone.ZoneDirectoryException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 合服路由规则（纯逻辑）：记录覆盖顺序、多级单元链、多区合并、缺 peer、非法值与环。
 * 资源库真实 SQL 与完整快照组装由 {@code ResourceZoneLoaderMergeRealDbTest} 覆盖。
 */
class ResourceZoneLoaderRoutingTest {

    @Test
    void noMergeRecordsProducesNoOverrides() {
        assertTrue(MergeRouteIndex.build(List.of(), Map.of()).isEmpty());
    }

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
    void laterRecordWinsForSameOldZoneAndUnit() {
        var earlier = new MergeRouteIndex.Merge(List.of(17), 18, List.of(30));
        var later = new MergeRouteIndex.Merge(List.of(17), 20, List.of(30));

        Map<Integer, ZoneRoute> routes = MergeRouteIndex.build(List.of(earlier, later),
                Map.of(18, "peer18:16210", 20, "peer20:16220"));

        assertEquals(20, routes.get(30).zoneUnitId());
        assertEquals("peer20:16220", routes.get(30).peer());
    }

    @Test
    void oneRecordCoversAllOldZonesAndFollowsUnitChain() {
        var first = new MergeRouteIndex.Merge(List.of(17), 18, List.of(30, 31, 32));
        var second = new MergeRouteIndex.Merge(List.of(18), 20, List.of(33));

        Map<Integer, ZoneRoute> routes = MergeRouteIndex.build(List.of(first, second),
                Map.of(20, "peer20:16220"));

        assertEquals(Set.of(30, 31, 32, 33), routes.keySet());
        for (int zoneId : List.of(30, 31, 32, 33)) {
            assertEquals(20, routes.get(zoneId).zoneUnitId(), "zone " + zoneId);
            assertEquals("peer20:16220", routes.get(zoneId).peer(), "zone " + zoneId);
        }
    }

    @Test
    void unitOnlyRecordDoesNotInventRoutesForZones() {
        var merge = new MergeRouteIndex.Merge(List.of(17), 18, List.of());

        assertTrue(MergeRouteIndex.build(List.of(merge), Map.of(18, "peer18:16210")).isEmpty(),
                "只有 FromZoneIds 中的老区号才产生客户端可查的路由");
    }

    @Test
    void missingPeerIsExplicitlyUnavailable() {
        var merge = new MergeRouteIndex.Merge(List.of(), 18, List.of(17));

        Map<Integer, ZoneRoute> routes = MergeRouteIndex.build(List.of(merge), Map.of());

        assertTrue(routes.get(17).peerMissing());
        assertEquals("", routes.get(17).peer());
    }

    @Test
    void invalidOldZoneIdFailsLoudly() {
        var merge = new MergeRouteIndex.Merge(List.of(), 18, List.of(0));

        assertThrows(ZoneDirectoryException.class, () -> MergeRouteIndex.build(List.of(merge), Map.of()));
    }

    @Test
    void invalidTargetUnitFailsLoudly() {
        var merge = new MergeRouteIndex.Merge(List.of(), 0, List.of(17));

        assertThrows(ZoneDirectoryException.class, () -> MergeRouteIndex.build(List.of(merge), Map.of()));
    }

    @Test
    void cyclicMergeChainFailsLoudly() {
        var a = new MergeRouteIndex.Merge(List.of(17), 18, List.of());
        var b = new MergeRouteIndex.Merge(List.of(18), 17, List.of(18));

        assertThrows(ZoneDirectoryException.class, () -> MergeRouteIndex.build(List.of(a, b), Map.of()));
    }
}
