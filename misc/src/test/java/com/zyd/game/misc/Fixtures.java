package com.zyd.game.misc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.misc.warzone.RemainderPolicy;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.zone.ZoneDefinition;
import com.zyd.game.misc.zone.ZoneDirectorySnapshot;
import com.zyd.game.misc.zone.ZoneResourceDefinition;
import com.zyd.game.misc.zone.ZoneStatus;

/**
 * 用例共用的输入构造器。
 *
 * <p><b>为什么要有它</b>：目录快照的构造器会在构造期校验三条不变量（zoneId 唯一、
 * 合服单元引用存在且唯一、单元非空）。用例里每处都手写这些列表，改一条不变量就要改十几处，
 * 而且很难看出「这一条用例到底在测什么」—— 构造噪音会盖住断言。
 *
 * <p><b>这里不做的校验</b>：本类不做任何额外校验，非法输入原样抛给被测类型 ——
 * 用例要能构造出「非法目录」，才能验证被测类型会拒绝它。
 */
public final class Fixtures {

    public static final long DAY = 86_400_000L;

    private Fixtures() {
    }

    /** 一个区服；{@code resourceId} 相同即为同一合服单元。 */
    public static ZoneDefinition zone(int zoneId, long openTimeMs, ZoneStatus status, int resourceId) {
        return new ZoneDefinition(zoneId, "zone-" + zoneId, openTimeMs, status, resourceId, null);
    }

    /** 同上，但带隔离域。 */
    public static ZoneDefinition zoneIn(int zoneId, long openTimeMs, ZoneStatus status, int resourceId,
                                        String isolationKey) {
        return new ZoneDefinition(zoneId, "zone-" + zoneId, openTimeMs, status, resourceId, isolationKey);
    }

    /**
     * 由区服列表自动推出合服单元（按 resourceId 分组）。
     *
     * <p>注意：这样构造出的目录里，<b>每个</b> zoneId 都属于某个单元 —— 单体服也各自成为一个单元。
     * 这是最常见的形态；要测「目录里有、单元里没有」的形态请用另一个重载。
     */
    public static ZoneDirectorySnapshot directory(long version, long createdAtMs, ZoneDefinition... zones) {
        Map<Integer, List<Integer>> byResource = new LinkedHashMap<>();
        for (ZoneDefinition zone : zones) {
            byResource.computeIfAbsent(zone.resourceId(), key -> new ArrayList<>()).add(zone.zoneId());
        }
        List<ZoneResourceDefinition> resources = new ArrayList<>();
        byResource.forEach((resourceId, zoneIds) -> resources.add(new ZoneResourceDefinition(resourceId, zoneIds)));
        return new ZoneDirectorySnapshot(version, createdAtMs, List.of(zones), resources);
    }

    /** 显式给单元（用于构造非法目录：未知 zoneId、同一 zoneId 属于两个单元）。 */
    public static ZoneDirectorySnapshot directoryWith(long version, long createdAtMs, List<ZoneDefinition> zones,
                                                      List<ZoneResourceDefinition> resources) {
        return new ZoneDirectorySnapshot(version, createdAtMs, zones, resources);
    }

    public static ZoneResourceDefinition resource(int resourceId, Integer... zoneIds) {
        return new ZoneResourceDefinition(resourceId, List.of(zoneIds));
    }

    public static WarZoneRule.ExplicitList explicit(String purpose, String periodKey, long ruleVersion,
                                                    List<List<Integer>> groups) {
        return new WarZoneRule.ExplicitList(purpose, periodKey, ruleVersion, groups);
    }

    public static WarZoneRule.OpenTimeGrouped grouped(String purpose, String periodKey, long ruleVersion,
                                                      int groupSize, int minOpenDays, RemainderPolicy policy) {
        return new WarZoneRule.OpenTimeGrouped(purpose, periodKey, ruleVersion, groupSize, minOpenDays, policy,
                java.util.Set.of(ZoneStatus.OPEN));
    }

    /** 按编号区间分段（{@code ranges} 顺序即组号）。 */
    public static WarZoneRule.ZoneRangeGrouped rangeGrouped(String purpose, String periodKey, long ruleVersion,
                                                            int minOpenDays, java.util.List<int[]> ranges) {
        java.util.List<com.zyd.game.misc.warzone.ZoneIdRange> zones = new java.util.ArrayList<>();
        for (int[] range : ranges) {
            zones.add(new com.zyd.game.misc.warzone.ZoneIdRange(range[0], range[1]));
        }
        return new WarZoneRule.ZoneRangeGrouped(purpose, periodKey, ruleVersion, zones, minOpenDays,
                java.util.Set.of(ZoneStatus.OPEN));
    }

    /** 全服唯一逻辑战区。 */
    public static WarZoneRule.SingletonGlobal singletonGlobal(String purpose, String periodKey, long ruleVersion,
                                                              boolean allowEmptyDirectory) {
        return new WarZoneRule.SingletonGlobal(purpose, periodKey, ruleVersion,
                java.util.Set.of(ZoneStatus.OPEN), allowEmptyDirectory);
    }
}