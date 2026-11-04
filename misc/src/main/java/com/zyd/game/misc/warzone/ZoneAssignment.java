package com.zyd.game.misc.warzone;

import java.util.List;
import java.util.Objects;

/**
 * 预览里的一组成员（<b>尚未发布</b>）。
 *
 * @param groupIndex  组号，从 0 开始
 * @param zoneIds     成员区服（升序、不可变）
 * @param resourceIds 成员涉及的合服单元（升序、不可变）
 */
public record ZoneAssignment(int groupIndex, List<Integer> zoneIds, List<Integer> resourceIds) {

    public ZoneAssignment {
        Objects.requireNonNull(zoneIds, "zoneIds");
        Objects.requireNonNull(resourceIds, "resourceIds");
        if (groupIndex < 0) {
            throw new IllegalArgumentException("groupIndex 不能为负：" + groupIndex);
        }
        zoneIds = List.copyOf(zoneIds);
        resourceIds = List.copyOf(resourceIds);
    }
}