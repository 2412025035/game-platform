package com.zyd.game.loginserver.zone;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.zyd.game.misc.zone.ZoneDirectoryException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 合服路由目标解析（纯逻辑）：记录覆盖顺序、多级单元链、多区合并、单元级记录、非法值与环。
 * M2 终态起本层只解析目标 zoneUnitId，peer 由控制面路由快照按目标单元提供。
 */
class ResourceZoneLoaderRoutingTest {

    @Test
    void noMergeRecordsProducesNoOldZoneTargets() {
        assertTrue(MergeRouteIndex.oldZoneTargets(List.of()).isEmpty());
        assertEquals(18, MergeRouteIndex.resolveUnit(18, List.of()));
    }

    @Test
    void oldZoneFollowsUnitChainToFinalUnit() {
        var first = new MergeRouteIndex.Merge(List.of(17), 18, List.of(17));
        var second = new MergeRouteIndex.Merge(List.of(18), 20, List.of(18));

        Map<Integer, Integer> targets = MergeRouteIndex.oldZoneTargets(List.of(first, second));

        assertEquals(Map.of(17, 20, 18, 20), targets);
        assertEquals(20, MergeRouteIndex.resolveUnit(17, List.of(first, second)));
        assertEquals(20, MergeRouteIndex.resolveUnit(18, List.of(first, second)));
    }

    @Test
    void laterRecordWinsForSameOldZoneAndUnit() {
        var earlier = new MergeRouteIndex.Merge(List.of(17), 18, List.of(30));
        var later = new MergeRouteIndex.Merge(List.of(17), 20, List.of(30));

        Map<Integer, Integer> targets = MergeRouteIndex.oldZoneTargets(List.of(earlier, later));

        assertEquals(20, targets.get(30));
    }

    @Test
    void oneRecordCoversAllOldZonesAndFollowsUnitChain() {
        var first = new MergeRouteIndex.Merge(List.of(17), 18, List.of(30, 31, 32));
        var second = new MergeRouteIndex.Merge(List.of(18), 20, List.of(33));

        Map<Integer, Integer> targets = MergeRouteIndex.oldZoneTargets(List.of(first, second));

        assertEquals(Map.of(30, 20, 31, 20, 32, 20, 33, 20), targets);
    }

    @Test
    void unitOnlyRecordDoesNotInventRoutesForZones() {
        var merge = new MergeRouteIndex.Merge(List.of(17), 18, List.of());

        assertTrue(MergeRouteIndex.oldZoneTargets(List.of(merge)).isEmpty(),
                "只有 FromZoneIds 中的老区号才产生客户端可查的路由");
        assertEquals(18, MergeRouteIndex.resolveUnit(17, List.of(merge)));
    }

    @Test
    void invalidOldZoneIdFailsLoudly() {
        var merge = new MergeRouteIndex.Merge(List.of(), 18, List.of(0));

        assertThrows(ZoneDirectoryException.class, () -> MergeRouteIndex.oldZoneTargets(List.of(merge)));
    }

    @Test
    void invalidTargetUnitFailsLoudly() {
        var merge = new MergeRouteIndex.Merge(List.of(), 0, List.of(17));

        assertThrows(ZoneDirectoryException.class, () -> MergeRouteIndex.oldZoneTargets(List.of(merge)));
        assertThrows(ZoneDirectoryException.class, () -> MergeRouteIndex.resolveUnit(0, List.of()));
    }

    @Test
    void cyclicMergeChainFailsLoudly() {
        var a = new MergeRouteIndex.Merge(List.of(17), 18, List.of());
        var b = new MergeRouteIndex.Merge(List.of(18), 17, List.of(18));

        assertThrows(ZoneDirectoryException.class, () -> MergeRouteIndex.resolveUnit(17, List.of(a, b)));
        assertThrows(ZoneDirectoryException.class, () -> MergeRouteIndex.oldZoneTargets(List.of(a, b)));
    }
}