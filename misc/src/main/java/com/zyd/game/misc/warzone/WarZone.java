package com.zyd.game.misc.warzone;

import java.util.List;
import java.util.Objects;

/**
 * 一个战区：身份 + 成员。
 *
 * <p><b>为什么同时带 {@code zoneIds} 与 {@code resourceIds}</b>：查询方有时按区服问
 * （「我这个服在哪」），有时按合服单元问（「这个资源单元在哪个战区」）。
 * 只存其中一个，另一方向就要在查询时重算 —— 而重算会引入第二份「合服映射」。
 *
 * @param ref         战区身份
 * @param zoneIds     成员区服，<b>升序且不可变</b>
 * @param resourceIds 成员涉及的合服单元，<b>升序且不可变</b>
 */
public record WarZone(WarZoneRef ref, List<Integer> zoneIds, List<Integer> resourceIds) {

    public WarZone {
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(zoneIds, "zoneIds");
        Objects.requireNonNull(resourceIds, "resourceIds");
        if (zoneIds.isEmpty()) {
            throw new IllegalArgumentException("战区不能没有成员：" + ref);
        }
        zoneIds = List.copyOf(zoneIds);
        resourceIds = List.copyOf(resourceIds);
    }
}