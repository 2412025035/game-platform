package com.zyd.game.misc.warzone;

import java.util.List;
import java.util.Objects;

/**
 * 一次划分的<b>预览结果</b>：分组 + 排除清单 + 摘要，<b>尚未发布</b>。
 *
 * <p><b>为什么预览与发布共用同一个对象</b>：如果预览用一套结构、发布用另一套，
 * 那么「预览看到的」和「真正发出去的」可能不是同一份东西 —— 而这类差异只会在活动开始时暴露。
 * 发布侧只负责给这份结果加上版本身份与生效区间。
 *
 * @param purpose          用途
 * @param periodKey        周期
 * @param ruleVersion      规则版本
 * @param directoryVersion 目录版本
 * @param basisMs          计算基准时间（开服天数按它算）
 * @param groups           分组（按 groupIndex 升序、不可变）
 * @param exclusions       排除清单（按 zoneId 升序、不可变）
 * @param digest           内容摘要（见 {@link WarZoneDigest}）
 */
public record PartitionPlan(String purpose, String periodKey, long ruleVersion, long directoryVersion,
                            long basisMs, List<ZoneAssignment> groups, List<Exclusion> exclusions,
                            String digest) {

    public PartitionPlan {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(periodKey, "periodKey");
        Objects.requireNonNull(groups, "groups");
        Objects.requireNonNull(exclusions, "exclusions");
        Objects.requireNonNull(digest, "digest");
        groups = List.copyOf(groups);
        exclusions = List.copyOf(exclusions);
    }

    /** 全部被分配的 zoneId（升序、不可变）。 */
    public List<Integer> assignedZoneIds() {
        java.util.List<Integer> ids = new java.util.ArrayList<>();
        for (ZoneAssignment group : groups) {
            ids.addAll(group.zoneIds());
        }
        ids.sort(Integer::compare);
        return java.util.Collections.unmodifiableList(ids);
    }

    /**
     * 转成待发布的战区列表（{@link WarZone}）：组号 → 战区身份 {@code (purpose, periodKey, groupIndex)}。
     *
     * <p><b>为什么放在这里而不是发布侧</b>：身份的三个组成部分都来自本对象；
     * 让每个存储适配器各自拼一次，就会有人漏掉 {@code periodKey}，而漏掉的后果是
     * 「跨周期查不到」—— 一个不会在写入时报错的错误。
     */
    public List<WarZone> toWarZones() {
        java.util.List<WarZone> warZones = new java.util.ArrayList<>(groups.size());
        for (ZoneAssignment group : groups) {
            warZones.add(new WarZone(new WarZoneRef(purpose, periodKey, group.groupIndex()),
                    group.zoneIds(), group.resourceIds()));
        }
        return java.util.Collections.unmodifiableList(warZones);
    }
}