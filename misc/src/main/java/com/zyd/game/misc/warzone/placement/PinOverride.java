package com.zyd.game.misc.warzone.placement;

import java.util.Objects;

/**
 * <b>显式指定</b>的承载覆盖：在默认全自动分片之上，允许运维把某个范围固定到指定节点。
 *
 * <p><b>为什么需要它</b>：全自动能覆盖 90% 的活动，但有两类场景必须能说「就要这台」：
 * <ul>
 *   <li>全服唯一权威核心服 —— 全服只有一个逻辑战区，必须钉在主节点上，备节点只做接管；</li>
 *   <li>大 R 独享区 —— 某一段区服要给高性能独享机器，其余继续自动铺排。</li>
 * </ul>
 *
 * <p><b>为什么是 sealed</b>：新增一种指定方式必须显式处理「它覆盖哪些组」与
 * 「它会不会把一个组拆开」两件事。用开放接口加个 {@code default} 实现会让新形态绕过拆分校验。
 *
 * <p><b>优先级</b>：显式指定高于自动分片。若两条指定对同一个组给出不同目标，报
 * {@link PlacementCode#CONFLICTING_PIN}，不做「后者覆盖前者」这种依赖列表顺序的猜测。
 */
public sealed interface PinOverride {

    /** 目标节点 id。 */
    String targetNodeId();

    /** 全部逻辑战区固定到指定节点（典型：全服唯一权威核心服）。 */
    record AllGroups(String targetNodeId) implements PinOverride {

        public AllGroups {
            requireTarget(targetNodeId);
        }
    }

    /**
     * 指定某个逻辑战区固定到指定节点。
     *
     * @param groupIndex 组号（必须存在于本次计算所用的战区快照里，否则报
     *                   {@link PlacementCode#UNKNOWN_GROUP}）
     */
    record SpecificGroup(int groupIndex, String targetNodeId) implements PinOverride {

        public SpecificGroup {
            requireTarget(targetNodeId);
            if (groupIndex < 0) {
                throw new IllegalArgumentException("groupIndex 不能为负：" + groupIndex);
            }
        }
    }

    /**
     * 指定一段 zoneId 固定到指定节点。
     *
     * <p><b>关键约束</b>：它按<b>区服编号</b>表达，而承载的最小单位是<b>整个逻辑战区</b>。
     * 因此只要某个逻辑战区<b>部分</b>落在这段区间里，就报
     * {@link PlacementCode#GROUP_PLACEMENT_SPLIT} 并指名组号与越界 zoneId ——
     * 不能「尽量放」，那会把一个组拆到两台进程上。
     *
     * @param minZoneId 区间下界（含）
     * @param maxZoneId 区间上界（含）
     */
    record ZoneRange(int minZoneId, int maxZoneId, String targetNodeId) implements PinOverride {

        public ZoneRange {
            requireTarget(targetNodeId);
            if (minZoneId <= 0) {
                throw new IllegalArgumentException("minZoneId 必须为正：" + minZoneId);
            }
            if (maxZoneId < minZoneId) {
                throw new IllegalArgumentException("maxZoneId 不能小于 minZoneId：" + minZoneId + "~" + maxZoneId);
            }
        }

        /** 该 zoneId 是否落在本区间（含两端）。 */
        public boolean contains(int zoneId) {
            return zoneId >= minZoneId && zoneId <= maxZoneId;
        }

        @Override
        public String toString() {
            return minZoneId + "~" + maxZoneId + " -> " + targetNodeId;
        }
    }

    /** 共用校验：目标节点 id 不能是空串（空串会在运行期变成「查不到节点」的隐晦错误）。 */
    private static void requireTarget(String targetNodeId) {
        Objects.requireNonNull(targetNodeId, "targetNodeId");
        if (targetNodeId.isBlank()) {
            throw new IllegalArgumentException("targetNodeId 不能为空");
        }
    }
}
