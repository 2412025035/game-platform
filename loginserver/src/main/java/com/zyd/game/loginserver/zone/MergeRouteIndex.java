package com.zyd.game.loginserver.zone;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.misc.zone.ZoneDirectoryException;

/**
 * 合服记录的只读路由目标解析。规则与 mainserver 的 {@code ZoneRedirectIndex} 对齐：
 * 记录按时间升序覆盖，单元跳转沿链走到最终目标；环或过长链直接失败。
 *
 * <p>M2 终态：本类只解析「最终目标 zoneUnitId」，不再拼接静态 peer——peer 来自控制面
 * 路由快照按目标单元查找（覆盖层作用在解析后的目标 zoneUnitId，因此合服老区自动继承新组）。
 */
final class MergeRouteIndex {

    private MergeRouteIndex() {
    }

    record Merge(List<Integer> fromUnitIds, int toUnitId, List<Integer> fromZoneIds) {
    }

    /**
     * 解析一个当前单元（zoneconfig.ZoneUnitId）沿合服链的最终目标单元。
     */
    static int resolveUnit(int unitId, List<Merge> merges) {
        if (unitId <= 0) {
            throw new ZoneDirectoryException("zoneconfig 含非法 ZoneUnitId：" + unitId);
        }
        Map<Integer, Integer> unitTargets = unitTargets(merges);
        return finalUnit(unitId, unitTargets);
    }

    /**
     * 合服记录里的老区号 → 最终目标单元；非法老区号/目标直接失败，不产生任何路由。
     */
    static Map<Integer, Integer> oldZoneTargets(List<Merge> merges) {
        Map<Integer, Integer> zoneTargets = new LinkedHashMap<>();
        Map<Integer, Integer> unitTargets = unitTargets(merges);
        for (Merge merge : merges) {
            for (Integer zoneId : merge.fromZoneIds()) {
                zoneTargets.put(zoneId, merge.toUnitId());
            }
        }
        Map<Integer, Integer> result = new LinkedHashMap<>();
        for (Map.Entry<Integer, Integer> entry : zoneTargets.entrySet()) {
            Integer zoneId = entry.getKey();
            int target = finalUnit(entry.getValue() == null ? 0 : entry.getValue().intValue(), unitTargets);
            if (zoneId == null || zoneId.intValue() <= 0 || target <= 0) {
                throw new ZoneDirectoryException("zonemergerecord 含非法区号/目标单元：zoneId=" + zoneId
                        + " targetUnit=" + target);
            }
            result.put(zoneId, Integer.valueOf(target));
        }
        return result;
    }

    private static Map<Integer, Integer> unitTargets(List<Merge> merges) {
        Map<Integer, Integer> unitTargets = new LinkedHashMap<>();
        for (Merge merge : merges) {
            for (Integer unitId : merge.fromUnitIds()) {
                unitTargets.put(unitId, merge.toUnitId());
            }
        }
        return unitTargets;
    }

    private static int finalUnit(int initial, Map<Integer, Integer> unitTargets) {
        if (initial <= 0) {
            throw new ZoneDirectoryException("zonemergerecord 含非法目标单元：" + initial);
        }
        int current = initial;
        int guard = unitTargets.size() + 1;
        while (guard-- > 0) {
            Integer next = unitTargets.get(current);
            if (next == null) {
                if (current <= 0) {
                    throw new ZoneDirectoryException("zonemergerecord 含非法目标单元：" + current);
                }
                return current;
            }
            current = next.intValue();
        }
        throw new ZoneDirectoryException("zonemergerecord 的单元链存在环或过长：从 " + initial + " 开始");
    }
}