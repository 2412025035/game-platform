package com.zyd.game.misc.zone;

import java.util.List;
import java.util.Objects;

/**
 * 合服单元：{@code resourceId} 相同的区服是<b>一个不可拆散的整体</b>。
 *
 * <p><b>为什么要有这个概念</b>：合服之后多个逻辑区服共享同一份数据与资源。
 * 把它们分到两个战区，等于让两个战区同时写同一份数据 —— 这类事故在数据侧才看得出来，
 * 所以必须在<b>划分时</b>就拒绝（校验码 {@code MERGE_UNIT_SPLIT}）。
 *
 * @param resourceId 单元 id
 * @param zoneIds    单元内的区服 id，<b>升序且不可变</b>；由 {@link ZoneDirectorySnapshot} 构造时保证
 */
public record ZoneResourceDefinition(int resourceId, List<Integer> zoneIds) {

    public ZoneResourceDefinition {
        Objects.requireNonNull(zoneIds, "zoneIds");
        if (resourceId <= 0) {
            throw new IllegalArgumentException("resourceId 必须为正：" + resourceId);
        }
        if (zoneIds.isEmpty()) {
            throw new IllegalArgumentException("合服单元不能为空：resourceId=" + resourceId);
        }
        zoneIds = List.copyOf(zoneIds);
    }

    /** 单元内的<b>代表服</b>：最小 zoneId。排序与摘要用它，避免「同一单元不同进程选出不同代表」。 */
    public int representativeZoneId() {
        int min = Integer.MAX_VALUE;
        for (int zoneId : zoneIds) {
            min = Math.min(min, zoneId);
        }
        return min;
    }
}
