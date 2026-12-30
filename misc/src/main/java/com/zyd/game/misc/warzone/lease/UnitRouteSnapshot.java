package com.zyd.game.misc.warzone.lease;

import java.util.Map;
import java.util.Optional;

/**
 * 控制面路由快照（M2 终态）：一次读取 {@code game_unit_lease} + {@code control_plane_unit_route}
 * 的合并结果。
 *
 * <p><b>没有「静态模式」</b>：表必存在、至少一行、每行都有 {@code RouteVersion > 0} 与匹配的
 * 路由行，否则构造直接失败（启动期进程拒绝启动；运行期保留上一份，超 TTL 后 fail-closed）。
 *
 * @param routeVersion 快照内各单元路由版本的最大值（单调递增；必 > 0）
 * @param loadedAtMs   本次成功加载时刻（数据面时钟）
 * @param ttlMs        快照有效期（取各单元的最小值，毫秒）
 * @param units        按 {@code ZoneUnitId} 索引的单元路由
 */
public record UnitRouteSnapshot(long routeVersion, long loadedAtMs, long ttlMs,
                                Map<Integer, UnitRoute> units) {

    public UnitRouteSnapshot {
        if (units == null || units.isEmpty()) {
            throw new IllegalArgumentException("控制面路由快照为空（control_plane_unit_route 没有行）");
        }
        units = Map.copyOf(units);
        if (routeVersion <= 0) {
            throw new IllegalArgumentException("routeVersion 必须为正：" + routeVersion);
        }
        if (ttlMs <= 0) {
            throw new IllegalArgumentException("ttlMs 必须为正：" + ttlMs);
        }
        if (loadedAtMs < 0) {
            throw new IllegalArgumentException("loadedAtMs 不能为负：" + loadedAtMs);
        }
    }

    public Optional<UnitRoute> unit(int zoneUnitId) {
        return Optional.ofNullable(units.get(Integer.valueOf(zoneUnitId)));
    }

    /** 是否已超过有效期（{@code loadedAtMs + ttlMs <= nowMs}）。 */
    public boolean expiredAt(long nowMs) {
        return nowMs - loadedAtMs >= ttlMs;
    }
}
