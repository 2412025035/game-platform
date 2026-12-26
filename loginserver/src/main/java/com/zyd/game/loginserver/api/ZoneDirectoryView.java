package com.zyd.game.loginserver.api;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.risk.RiskSnapshotKeys;

import java.util.List;
import java.util.Set;
import java.util.function.IntUnaryOperator;

/**
 * 区服列表的对外只读视图；不暴露注册人数等未实现字段。
 *
 * @param lastLoginStatus {@code AVAILABLE}/{@code NONE}/{@code UNAVAILABLE}，
 *                        区分“查到了登录记录”“确实没有记录”和“角色服务不可用”
 * @param lastLoginZoneId 最近一次登录的原始区服；无记录/未知为 0
 * @param lastLoginAtMs   最近一次登录时间；无记录/未知为 0
 * @param canaryGroup     本次分流命中的灰度组（未启用灰度为 {@code default}）
 */
public record ZoneDirectoryView(List<ZoneView> zones, String lastLoginStatus,
                                int lastLoginZoneId, long lastLoginAtMs, String canaryGroup) {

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

    public static ZoneDirectoryView from(List<LoginProperties.Zone> source) {
        return from(source, null, LAST_LOGIN_NONE);
    }

    public static ZoneDirectoryView from(List<LoginProperties.Zone> source, LastLogin lastLogin,
                                         String lastLoginStatus) {
        return from(source, lastLogin, lastLoginStatus, zoneId -> 0);
    }

    /**
     * @param unitResolver 原始区号 → 合服后的目标 unit；查不到返回 0。
     *                     用于原始区服已从展示列表移除时标记其有效目标服。
     */
    public static ZoneDirectoryView from(List<LoginProperties.Zone> source, LastLogin lastLogin,
                                         String lastLoginStatus, IntUnaryOperator unitResolver) {
        return from(source, lastLogin, lastLoginStatus, unitResolver, RiskSnapshotKeys.DEFAULT_GROUP);
    }

    /**
     * @param unitResolver 原始区号 → 合服后的目标 unit；查不到返回 0。
     *                     用于原始区服已从展示列表移除时标记其有效目标服。
     * @param canaryGroup  本次分流命中的灰度组（只用于回显，不参与筛选：筛选由调用方做）
     */
    public static ZoneDirectoryView from(List<LoginProperties.Zone> source, LastLogin lastLogin,
                                         String lastLoginStatus, IntUnaryOperator unitResolver,
                                         String canaryGroup) {
        return from(source, lastLogin, lastLoginStatus, unitResolver, canaryGroup, Set.of());
    }

    /**
     * 带满员快照的构造：注册人数达到上限的区服展示为 {@code FULL} 且不可选。
     * 只影响列表展示；{@code /choose} 仍由区服 owner 按是否新建角色裁决（已有角色可正常登录）。
     */
    public static ZoneDirectoryView from(List<LoginProperties.Zone> source, LastLogin lastLogin,
                                         String lastLoginStatus, IntUnaryOperator unitResolver,
                                         String canaryGroup, Set<Integer> registerFullZoneIds) {
        int lastZoneId = lastLogin == null ? 0 : lastLogin.zoneId();
        int lastUnitId = lastLogin == null ? 0 : unitResolver.applyAsInt(lastZoneId);
        final int markedUnitId = lastUnitId;
        final Set<Integer> fullZones = registerFullZoneIds == null ? Set.of() : registerFullZoneIds;
        List<ZoneView> result = source.stream()
                .map(zone -> {
                    boolean openSelectable = zone.open() && zone.hostPort() != null
                            && !zone.hostPort().isBlank();
                    boolean registerFull = openSelectable
                            && fullZones.contains(Integer.valueOf(zone.zoneId()));
                    boolean selectable = openSelectable && !registerFull;
                    boolean last = lastLogin != null && (zone.zoneId() == lastZoneId
                            || markedUnitId != 0 && zone.zoneUnitId() == markedUnitId);
                    String state = !openSelectable ? "CLOSED" : registerFull ? "FULL" : "OPEN";
                    return new ZoneView(zone.zoneId(), zone.zoneUnitId(), zone.name(), zone.hostPort(),
                            state, selectable, List.of(), last);
                })
                .toList();
        return new ZoneDirectoryView(result, lastLoginStatus, lastZoneId,
                lastLogin == null ? 0L : lastLogin.atMs(),
                canaryGroup == null || canaryGroup.isBlank()
                        ? RiskSnapshotKeys.DEFAULT_GROUP : canaryGroup.trim());
    }

    public record ZoneView(int zoneId, int zoneUnitId, String name, String hostPort, String state,
                           boolean selectable, List<Integer> mergedFrom, boolean lastLogin) {
    }

    /**
     * 角色查询成功且至少一个角色有真实 LatestLoginTime。
     */
    public record LastLogin(int zoneId, long atMs) {
    }
}
