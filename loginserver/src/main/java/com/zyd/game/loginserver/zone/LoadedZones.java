package com.zyd.game.loginserver.zone;

import com.zyd.game.loginserver.LoginProperties;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 一次快照加载得到的区服目录：展示列表、路由与控制面快照版本/有效期。
 * 三者来自同一份快照，避免 /zones 与 /choose 指向不同进程组。
 *
 * <p>{@code registerFullZoneIds} 来自 {@code zone_register_counter} 与 {@code zoneconfig} 的
 * {@code EnableLimitRegister/MaxRegisterCount}；该表尚未迁移或读取失败时为空集（宁可不标记满员，
 * 绝不误报满员；{@code /choose} 仍由 owner 的建号路径裁决）。
 *
 * @param zones               区服展示列表
 * @param routes              zoneId → 路由（含合服老区）
 * @param registerFullZoneIds 满员区服 id 快照
 * @param routeVersion        本次快照的路由版本（控制面 {@code RouteVersion} 最大值）
 * @param ttlMs               快照有效期（毫秒）；超期后所有路由 fail-closed
 */
public record LoadedZones(List<LoginProperties.Zone> zones, Map<Integer, ZoneRoute> routes,
                          Set<Integer> registerFullZoneIds, long routeVersion, long ttlMs) {

    public LoadedZones {
        zones = List.copyOf(zones);
        routes = Map.copyOf(routes);
        registerFullZoneIds = registerFullZoneIds == null ? Set.of() : Set.copyOf(registerFullZoneIds);
        if (routeVersion <= 0) {
            throw new IllegalArgumentException("routeVersion 必须为正：" + routeVersion);
        }
        if (ttlMs <= 0) {
            throw new IllegalArgumentException("ttlMs 必须为正：" + ttlMs);
        }
    }

    public Optional<ZoneRoute> route(int zoneId) {
        return Optional.ofNullable(routes.get(zoneId));
    }

    /**
     * 快照超 TTL 后的 fail-closed 视图：所有路由改为显式不可用（保留 zoneId/zoneUnitId/版本），
     * 不保留任何 peer；{@code allRoutesHavePeers()} 随之变 false。
     */
    public LoadedZones withRoutesUnavailable() {
        Map<Integer, ZoneRoute> unavailable = new LinkedHashMap<>();
        for (Integer zoneId : routes.keySet()) {
            ZoneRoute route = routes.get(zoneId);
            unavailable.put(zoneId, ZoneRoute.unavailable(zoneId.intValue(), route.zoneUnitId(),
                    route.routeVersion()));
        }
        return new LoadedZones(zones, unavailable, registerFullZoneIds, routeVersion, ttlMs);
    }
}