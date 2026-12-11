package com.zyd.game.loginserver.zone;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import com.zyd.game.loginserver.LoginProperties;

/**
 * 配置化目录：来自 {@code login.zones}。
 *
 * <p><b>构造即校验</b>：zoneId 重复会让「按 id 查」返回哪个变成未定义，
 * 所以在构造时就拒绝，而不是在登录时随机选一个。
 *
 * <p><b>不可变</b>：构造后只读，可跨请求共享。
 */
public final class ConfiguredZoneDirectory implements ZoneDirectory {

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
}
