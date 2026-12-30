package com.zyd.game.loginserver.api;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.zone.ZoneRoute;
import com.zyd.game.risk.RiskSnapshotKeys;

import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.IntUnaryOperator;

/**
 * 区服列表的对外只读视图；不暴露注册人数等未实现字段。
 *
 * @param lastLoginStatus {@code AVAILABLE}/{@code NONE}/{@code UNAVAILABLE}，
 *                        区分“查到了登录记录”“确实没有记录”和“角色服务不可用”
 * @param lastLoginZoneId 最近一次登录的原始区服；无记录/未知为 0
 * @param lastLoginAtMs   最近一次登录时间；无记录/未知为 0
 * @param canaryGroup     本次分流命中的灰度组（未启用灰度为 {@code default}）
 * @param routeVersion    本次选服依据的控制面路由快照版本（M2；排障与观测）
 */
public record ZoneDirectoryView(List<ZoneView> zones, String lastLoginStatus,
                                int lastLoginZoneId, long lastLoginAtMs, String canaryGroup,
                                long routeVersion) {

    public static final String LAST_LOGIN_AVAILABLE = "AVAILABLE";
    public static final String LAST_LOGIN_NONE = "NONE";
    public static final String LAST_LOGIN_UNAVAILABLE = "UNAVAILABLE";

    /**
     * 从角色摘要选最近登录的原始区服；同时间取较小 zoneId，保证结果稳定。
     */
    public static LastLogin selectLastLogin(List<com.zyd.game.rpc.account.UserRoleSummary> roles) {
        LastLogin result = null;
        for (com.zyd.game.rpc.account.UserRoleSummary role : roles) {
            if (role.lastLoginTimeMs() <= 0) {
                continue;
            }
            if (result == null || role.lastLoginTimeMs() > result.atMs()
                    || role.lastLoginTimeMs() == result.atMs() && role.zoneId() < result.zoneId()) {
                result = new LastLogin(role.zoneId(), role.lastLoginTimeMs());
            }
        }
        return result;
    }

    /**
     * 构造区服列表视图（M2 终态唯一入口）。
     *
     * @param unitResolver        原始区号 → 合服后的目标 unit；查不到返回 0
     * @param routeLookup         区号 → 控制面路由快照中的路由（可返回 null 表示缺行，fail-closed）
     * @param clientVersion       客户端版本（最低版本门槛比较）
     * @param clientAssetBuild    客户端外壳 buildId（最低资源门槛比较）
     * @param routeVersion        本次路由快照版本
     */
    public static ZoneDirectoryView from(List<LoginProperties.Zone> source, LastLogin lastLogin,
                                         String lastLoginStatus, IntUnaryOperator unitResolver,
                                         String canaryGroup, Set<Integer> registerFullZoneIds,
                                         IntFunction<ZoneRoute> routeLookup, String clientVersion,
                                         String clientAssetBuild, long routeVersion) {
        int lastZoneId = lastLogin == null ? 0 : lastLogin.zoneId();
        int lastUnitId = lastLogin == null ? 0 : unitResolver.applyAsInt(lastZoneId);
        final int markedUnitId = lastUnitId;
        final Set<Integer> fullZones = registerFullZoneIds == null ? Set.of() : registerFullZoneIds;
        List<ZoneView> result = source.stream()
                .map(zone -> {
                    boolean open = zone.open() && zone.hostPort() != null && !zone.hostPort().isBlank();
                    ZoneRoute route = routeLookup == null ? null : routeLookup.apply(zone.zoneId());
                    boolean routeAvailable = route != null && route.available();
                    boolean held = route != null && route.held();
                    boolean gateSatisfied = route == null || !route.requiresClientGate()
                            || route.clientSatisfiedBy(clientVersion, clientAssetBuild);
                    boolean registerFull = open && routeAvailable
                            && fullZones.contains(Integer.valueOf(zone.zoneId()));
                    boolean selectable = open && routeAvailable && gateSatisfied && !registerFull;
                    boolean last = lastLogin != null && (zone.zoneId() == lastZoneId
                            || markedUnitId != 0 && zone.zoneUnitId() == markedUnitId);
                    String state;
                    if (!open) {
                        state = "CLOSED";
                    } else if (held) {
                        state = "HELD";
                    } else if (!routeAvailable) {
                        state = "UNAVAILABLE";
                    } else if (!gateSatisfied) {
                        state = "UPDATE_REQUIRED";
                    } else if (registerFull) {
                        state = "FULL";
                    } else {
                        state = "OPEN";
                    }
                    return new ZoneView(zone.zoneId(), zone.zoneUnitId(), zone.name(), zone.hostPort(),
                            state, selectable, List.of(), last,
                            route == null ? "" : route.releaseGroup(),
                            route == null ? "" : route.minClientVersion(),
                            route == null ? "" : route.minClientAsset());
                })
                .toList();
        return new ZoneDirectoryView(result, lastLoginStatus, lastZoneId,
                lastLogin == null ? 0L : lastLogin.atMs(),
                canaryGroup == null || canaryGroup.isBlank()
                        ? RiskSnapshotKeys.DEFAULT_GROUP : canaryGroup.trim(),
                routeVersion);
    }

    public record ZoneView(int zoneId, int zoneUnitId, String name, String hostPort, String state,
                           boolean selectable, List<Integer> mergedFrom, boolean lastLogin,
                           String releaseGroup, String minClientVersion, String minClientAsset) {
    }

    /**
     * 角色查询成功且至少一个角色有真实 LatestLoginTime。
     */
    public record LastLogin(int zoneId, long atMs) {
    }
}