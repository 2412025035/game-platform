package com.zyd.game.loginserver.zone;

import com.zyd.game.loginserver.LoginProperties;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 一次资源库读取得到的展示目录、owner 路由与满员快照；三者必须来自同一快照。
 *
 * <p>{@code registerFullZoneIds} 来自 {@code zone_register_counter} 与 {@code zoneconfig} 的
 * {@code EnableLimitRegister/MaxRegisterCount}；该表尚未迁移或读取失败时为空集（宁可暂不标记满员，
 * 绝不误报满员；{@code /choose} 仍由 owner 的建号路径裁决）。
 */
public record LoadedZones(List<LoginProperties.Zone> zones, Map<Integer, ZoneRoute> routes,
                          Set<Integer> registerFullZoneIds) {

    public LoadedZones {
        zones = List.copyOf(zones);
        routes = Map.copyOf(routes);
        registerFullZoneIds = registerFullZoneIds == null ? Set.of() : Set.copyOf(registerFullZoneIds);
    }

    /**
     * 无满员快照的构造（静态/测试目录用）。
     */
    public LoadedZones(List<LoginProperties.Zone> zones, Map<Integer, ZoneRoute> routes) {
        this(zones, routes, Set.of());
    }

    public Optional<ZoneRoute> route(int zoneId) {
        return Optional.ofNullable(routes.get(zoneId));
    }
}
