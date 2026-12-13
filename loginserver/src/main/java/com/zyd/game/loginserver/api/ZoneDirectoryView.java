package com.zyd.game.loginserver.api;

import java.util.List;

import com.zyd.game.loginserver.LoginProperties;

/** 区服列表的对外只读视图；不暴露注册人数等未实现字段。 */
public record ZoneDirectoryView(List<ZoneView> zones) {

    public record ZoneView(int zoneId, int zoneUnitId, String name, String hostPort, String state,
                           boolean selectable, List<Integer> mergedFrom) {
    }

    public static ZoneDirectoryView from(List<LoginProperties.Zone> source) {
        List<ZoneView> result = source.stream()
                .map(zone -> {
                    boolean selectable = zone.open() && zone.hostPort() != null && !zone.hostPort().isBlank();
                    return new ZoneView(zone.zoneId(), zone.zoneUnitId(), zone.name(), zone.hostPort(),
                            selectable ? "OPEN" : "CLOSED", selectable, List.of());
                })
                .toList();
        return new ZoneDirectoryView(result);
    }
}
