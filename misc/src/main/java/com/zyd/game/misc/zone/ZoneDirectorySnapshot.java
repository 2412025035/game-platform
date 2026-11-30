package com.zyd.game.misc.zone;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * 区服目录的<b>不可变快照</b>：战区计算只吃它。
 *
 * <p><b>为什么是快照而不是「读实时库」</b>：如果每次计算都读实时库，那么
 * ① 同一时刻三个进程可能算出三种结果；② 事后无法回答「这个战区是按哪份数据算的」；
 * ③ 查询进程必须能连库（而任务书 §8.2 的验收要求 GM 查询测试样例不依赖游戏服资源库凭据）。
 * 快照把这些都变成「输入的一部分」：版本号进 {@code digest}，谁都能复核。
 *
 * <p><b>构造期就校验的三条不变量</b>（违反即抛，不做「尽量兼容」）：
 * <ol>
 *   <li>{@code zoneId} 唯一 —— 重复会让「按 id 查」返回哪个变成未定义；</li>
 *   <li>合服单元里的每个 zoneId 都必须在目录里存在，且<b>只能属于一个</b>单元；</li>
 *   <li>合服单元非空（空单元没有意义，且会让代表服计算无解）。</li>
 * </ol>
 *
 * @param directoryVersion 目录版本号（由持久化侧分配，单调递增；进 {@code digest}）
 * @param createdAtMs      该版本的生成时间（用于校验 {@code basisMs} 不早于目录本身）
 * @param zones            全部区服，<b>按 zoneId 升序</b>
 * @param resources        全部合服单元，<b>按 resourceId 升序</b>
 */
public record ZoneDirectorySnapshot(long directoryVersion, long createdAtMs,
                                    List<ZoneDefinition> zones,
                                    List<ZoneResourceDefinition> resources) {

    public ZoneDirectorySnapshot {
        Objects.requireNonNull(zones, "zones");
        Objects.requireNonNull(resources, "resources");
        if (directoryVersion <= 0) {
            throw new ZoneDirectoryException("directoryVersion 必须为正：" + directoryVersion);
        }

        List<ZoneDefinition> sortedZones = new ArrayList<>(zones);
        sortedZones.sort((a, b) -> Integer.compare(a.zoneId(), b.zoneId()));
        Map<Integer, ZoneDefinition> byId = new HashMap<>(sortedZones.size() * 2);
        for (ZoneDefinition zone : sortedZones) {
            ZoneDefinition previous = byId.put(zone.zoneId(), zone);
            if (previous != null) {
                throw new ZoneDirectoryException("目录里 zoneId 重复：" + zone.zoneId());
            }
        }

        List<ZoneResourceDefinition> sortedResources = new ArrayList<>(resources);
        sortedResources.sort((a, b) -> Integer.compare(a.resourceId(), b.resourceId()));
        Map<Integer, Integer> zoneToResource = new HashMap<>(sortedZones.size() * 2);
        for (ZoneResourceDefinition resource : sortedResources) {
            for (int zoneId : resource.zoneIds()) {
                if (!byId.containsKey(zoneId)) {
                    throw new ZoneDirectoryException("合服单元 " + resource.resourceId()
                            + " 引用了目录里不存在的 zoneId=" + zoneId);
                }
                Integer previous = zoneToResource.put(zoneId, resource.resourceId());
                if (previous != null && previous != resource.resourceId()) {
                    throw new ZoneDirectoryException("zoneId=" + zoneId + " 同时属于两个合服单元："
                            + previous + " 与 " + resource.resourceId());
                }
            }
        }
        // 目录里有、但没被任何合服单元收进去的服：允许（单体服），但它的 resourceId 必须与目录字段一致。
        // 这里不额外校验 —— 校验会变成「两处都要维护同一事实」，而事实只应有一处。

        zones = List.copyOf(sortedZones);
        resources = List.copyOf(sortedResources);
    }

    /** 按 id 取区服；<b>未知就抛</b>（返回 null 会让「少一个服」在下游变成静默跳过）。 */
    public ZoneDefinition zone(int zoneId) {
        for (ZoneDefinition zone : zones) {
            if (zone.zoneId() == zoneId) {
                return zone;
            }
        }
        throw new ZoneDirectoryException("目录（版本 " + directoryVersion + "）里没有 zoneId=" + zoneId);
    }

    /** 这个 zoneId 是否在目录里（用于校验 {@code UNKNOWN_ZONE}，避免靠异常控制流程）。 */
    public boolean contains(int zoneId) {
        for (ZoneDefinition zone : zones) {
            if (zone.zoneId() == zoneId) {
                return true;
            }
        }
        return false;
    }

    /** zoneId → resourceId（来自目录字段）。 */
    public int resourceOf(int zoneId) {
        return zone(zoneId).resourceId();
    }

    /** 某个合服单元的全部 zoneId（升序）；单元不存在时返回只含该 zoneId 的单元素列表。 */
    public List<Integer> zoneIdsOfResource(int resourceId) {
        for (ZoneResourceDefinition resource : resources) {
            if (resource.resourceId() == resourceId) {
                return resource.zoneIds();
            }
        }
        return List.of(resourceId);
    }

    /** resourceId → 代表服（最小 zoneId）。 */
    public int representativeZoneIdOfResource(int resourceId) {
        for (ZoneResourceDefinition resource : resources) {
            if (resource.resourceId() == resourceId) {
                return resource.representativeZoneId();
            }
        }
        return resourceId;
    }

    /** 目录里全部 zoneId（升序，不可变）。 */
    public List<Integer> allZoneIds() {
        List<Integer> ids = new ArrayList<>(zones.size());
        for (ZoneDefinition zone : zones) {
            ids.add(zone.zoneId());
        }
        return Collections.unmodifiableList(ids);
    }

    /** 按 resourceId 分组的区服（升序 resourceId → 升序 zoneId），用于确定性遍历。 */
    public Map<Integer, List<Integer>> resourceGroups() {
        Map<Integer, List<Integer>> grouped = new TreeMap<>();
        for (ZoneDefinition zone : zones) {
            grouped.computeIfAbsent(zone.resourceId(), key -> new ArrayList<>()).add(zone.zoneId());
        }
        Map<Integer, List<Integer>> immutable = new LinkedHashMap<>();
        grouped.forEach((key, value) -> immutable.put(key, List.copyOf(value)));
        return Collections.unmodifiableMap(immutable);
    }
}
