package com.zyd.game.loginserver.zone;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.loginserver.LoginProperties;

/**
 * 配置化目录：来自 {@code login.zones}（本地/用例模式，无资源库时使用）。
 *
 * <p><b>构造即校验</b>：zoneId 重复会让「按 id 查」返回哪个变成未定义，所以在构造时就拒绝。
 *
 * <p><b>显式 peer</b>：每个配置区服必须显式给出 {@code peer}（{@code host:port}）；缺失时路由
 * 返回显式不可用（fail-closed），不再有「空 peer 沿用默认 account peer」的隐式回落。
 */
public final class ConfiguredZoneDirectory implements ZoneDirectory {

    /** 配置化目录没有控制面快照：固定版本 1（不是静态回落语义）。 */
    public static final long CONFIGURED_ROUTE_VERSION = 1L;

    private final List<LoginProperties.Zone> zones;

    public ConfiguredZoneDirectory(List<LoginProperties.Zone> zones) {
        Objects.requireNonNull(zones, "zones");
        java.util.Set<Integer> seen = new java.util.HashSet<>();
        for (LoginProperties.Zone zone : zones) {
            if (!seen.add(zone.zoneId())) {
                throw new IllegalStateException("login.zones 里 zoneId 重复：" + zone.zoneId());
            }
        }
        this.zones = List.copyOf(zones);
    }

    @Override
    public List<LoginProperties.Zone> all() {
        return zones;
    }

    @Override
    public Optional<LoginProperties.Zone> find(int zoneId) {
        for (LoginProperties.Zone zone : zones) {
            if (zone.zoneId() == zoneId) {
                return Optional.of(zone);
            }
        }
        return Optional.empty();
    }

    @Override
    public Optional<ZoneRoute> route(int zoneId) {
        return find(zoneId).map(zone -> {
            String peer = zone.peer() == null ? "" : zone.peer().trim();
            if (peer.isEmpty()) {
                return ZoneRoute.unavailable(zoneId, zone.zoneUnitId(), CONFIGURED_ROUTE_VERSION);
            }
            return ZoneRoute.available(zoneId, zone.zoneUnitId(), peer, CanaryRouter.DEFAULT_GROUP, 0L,
                    "", "", CONFIGURED_ROUTE_VERSION);
        });
    }

    @Override
    public long routeVersion() {
        return CONFIGURED_ROUTE_VERSION;
    }
}