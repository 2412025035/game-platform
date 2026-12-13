package com.zyd.game.loginserver.zone;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.zyd.game.loginserver.LoginProperties;

/** 一次资源库读取得到的展示目录与 owner 路由；两者必须来自同一快照。 */
public record LoadedZones(List<LoginProperties.Zone> zones, Map<Integer, ZoneRoute> routes) {

    public LoadedZones {
        zones = List.copyOf(zones);
        routes = Map.copyOf(routes);
    }

    public Optional<ZoneRoute> route(int zoneId) {
        return Optional.ofNullable(routes.get(zoneId));
    }
}
