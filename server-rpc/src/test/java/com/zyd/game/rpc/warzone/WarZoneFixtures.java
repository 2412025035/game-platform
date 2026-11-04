package com.zyd.game.rpc.warzone;

import java.util.ArrayList;
import java.util.List;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneResourceDefinition;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 端到端用例共用的输入（目录 / 规则 / 预览）。四个区服各自是一个合服单元。
 */
final class WarZoneFixtures {

    static final long DAY = 86_400_000L;
    static final long T0 = 1_000L * DAY;
    static final long BASIS = T0 + 10 * DAY;
    static final String PURPOSE = "ranking";
    static final String PERIOD = "2026-11-03";

    private WarZoneFixtures() {
    }

    static ZoneDirectorySnapshot directory() {
        return directoryWithClosedZone(0);
    }

    /** {@code closedZoneId} 为 0 表示全部 OPEN。 */
    static ZoneDirectorySnapshot directoryWithClosedZone(int closedZoneId) {
        List<ZoneDefinition> zones = new ArrayList<>();
        List<ZoneResourceDefinition> resources = new ArrayList<>();
        for (int zoneId = 1; zoneId <= 4; zoneId++) {
            ZoneStatus status = zoneId == closedZoneId ? ZoneStatus.CLOSED : ZoneStatus.OPEN;
            zones.add(new ZoneDefinition(zoneId, "zone-" + zoneId, T0 + (zoneId - 1) * DAY, status, zoneId, null));
            resources.add(new ZoneResourceDefinition(zoneId, List.of(zoneId)));
        }
        return new ZoneDirectorySnapshot(1L, T0, zones, resources);
    }

    static PartitionPlan plan(List<List<Integer>> groups) {
        return plan(PERIOD, groups, directory(), BASIS);
    }

    static PartitionPlan plan(String periodKey, List<List<Integer>> groups, ZoneDirectorySnapshot directory,
                              long basisMs) {
        return WarZonePartitionCalculator.plan(
                new WarZoneRule.ExplicitList(PURPOSE, periodKey, 1L, groups), directory, basisMs);
    }
}