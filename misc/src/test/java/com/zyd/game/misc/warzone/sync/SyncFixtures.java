package com.zyd.game.misc.warzone.sync;

import java.util.ArrayList;
import java.util.List;

import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZonePartitionCalculator;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneResourceDefinition;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 刷新用例共用的输入：四个 OPEN 区服、各自一个合服单元。
 *
 * <p>刻意不复用 {@code com.zyd.game.misc.Fixtures}：那个类是给「目录 / 规则」用的，
 * 这里的用例只关心「一份已发布快照长什么样」，直接构造能让断言读起来更近。
 */
final class SyncFixtures {

    static final long DAY = 86_400_000L;
    static final long T0 = 1_000L * DAY;
    static final long BASIS = T0 + 10 * DAY;
    static final String PURPOSE = "ranking";

    private SyncFixtures() {
    }

    static ZoneDirectorySnapshot directory() {
        List<ZoneDefinition> zones = new ArrayList<>();
        List<ZoneResourceDefinition> resources = new ArrayList<>();
        for (int zoneId = 1; zoneId <= 4; zoneId++) {
            zones.add(new ZoneDefinition(zoneId, "zone-" + zoneId, T0 + (zoneId - 1) * DAY,
                    ZoneStatus.OPEN, zoneId, null));
            resources.add(new ZoneResourceDefinition(zoneId, List.of(zoneId)));
        }
        return new ZoneDirectorySnapshot(1L, T0, zones, resources);
    }

    static PartitionPlan plan(String periodKey, List<List<Integer>> groups, long basisMs) {
        return WarZonePartitionCalculator.plan(
                new WarZoneRule.ExplicitList(PURPOSE, periodKey, 1L, groups), directory(), basisMs);
    }

    /** 一份内容自洽的已发布快照（摘要由 {@link WarZoneSnapshot#of} 计算）。 */
    static WarZoneSnapshot snapshot(String periodKey, long version, long fromMs, long toMs,
                                    List<List<Integer>> groups) {
        return WarZoneSnapshot.of(plan(periodKey, groups, fromMs), version, fromMs, toMs);
    }

    /** 摘要被改坏的快照：成员没变，但 digest 与内容对不上（模拟传输截断 / 存储被改）。 */
    static WarZoneSnapshot corrupted(WarZoneSnapshot original) {
        return new WarZoneSnapshot(original.purpose(), original.periodKey(), original.snapshotVersion(),
                original.directoryVersion(), original.ruleVersion(), original.effectiveFromMs(),
                original.effectiveToMs(), original.warZones(), "deadbeef");
    }

    /** 把一份快照的生效终点改掉（用来拼出「版本之间有空洞」的形态）。 */
    static WarZoneSnapshot withEnd(WarZoneSnapshot original, long toMs) {
        return new WarZoneSnapshot(original.purpose(), original.periodKey(), original.snapshotVersion(),
                original.directoryVersion(), original.ruleVersion(), original.effectiveFromMs(), toMs,
                original.warZones(), original.digest());
    }
}
