package com.zyd.game.loginserver.zone;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.misc.zone.ZoneDirectoryException;

/**
 * 合服记录的只读路由索引。规则与 mainserver 的 {@code ZoneRedirectIndex} 对齐：
 * 记录按时间升序覆盖，单元跳转沿链走到最终目标；环或过长链直接失败。
 */
final class MergeRouteIndex {

    private MergeRouteIndex() {
    }

    record Merge(List<Integer> fromUnitIds, int toUnitId, List<Integer> fromZoneIds) {
    }

    static Map<Integer, ZoneRoute> build(List<Merge> merges, Map<Integer, String> peerByUnit) {
        Map<Integer, Integer> zoneTargets = new LinkedHashMap<>();
        Map<Integer, Integer> unitTargets = new LinkedHashMap<>();
        for (Merge merge : merges) {
            for (Integer zoneId : merge.fromZoneIds()) {
                zoneTargets.put(zoneId, merge.toUnitId());
            }
            for (Integer unitId : merge.fromUnitIds()) {
                unitTargets.put(unitId, merge.toUnitId());
            }
        }
        Map<Integer, ZoneRoute> result = new LinkedHashMap<>();
        for (Integer zoneId : zoneTargets.keySet()) {
            int target = finalUnit(zoneTargets.get(zoneId), unitTargets);
            if (zoneId == null || zoneId <= 0 || target <= 0) {
                throw new ZoneDirectoryException("zonemergerecord 含非法区号/目标单元：zoneId=" + zoneId
                        + " targetUnit=" + target);
            }
            result.put(zoneId, new ZoneRoute(zoneId, target, peerByUnit.getOrDefault(target, "")));
        }
        return result;
    }

    private static int finalUnit(int initial, Map<Integer, Integer> unitTargets) {
        int current = initial;
        int guard = unitTargets.size() + 1;
        while (guard-- > 0) {
            Integer next = unitTargets.get(current);
            if (next == null) {
                return current;
            }
            current = next;
        }
        throw new ZoneDirectoryException("zonemergerecord 的单元链存在环或过长：从 " + initial + " 开始");
    }
}
