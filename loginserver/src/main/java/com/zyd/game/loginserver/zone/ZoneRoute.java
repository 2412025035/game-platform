package com.zyd.game.loginserver.zone;

/**
 * 选服 RPC 的内部路由结果（M2 终态：全字段替换，不再有双哨兵默认 peer）。
 *
 * <p>路由只有一个来源：控制面版本化快照（{@code control_plane_unit_route} +
 * {@code game_unit_lease}）解析后的结果。不可用态用显式 {@link Availability} 表达，
 * 不再用 {@code null}/空串约定「默认 peer」或「缺路由」。
 *
 * @param zoneId          客户端请求的原始区号（可能是已合服老区）
 * @param zoneUnitId      合服记录解析后的最终目标单元；未知时为请求区服自身的单元
 * @param peer            目标 owner 的互调地址 {@code host:port}；不可用态为空串
 * @param releaseGroup    目标进程组（发布组）名；不可用态为空串
 * @param ownerEpoch      归属代次（与 {@code game_unit_lease.OwnerEpoch} 一致；不可用态为 0）
 * @param minClientAsset  最低客户端外壳 build（空串 = 不要求，仅配置化开发目录使用）
 * @param minClientVersion 最低客户端版本（语义化版本；空串 = 不限制版本）
 * @param routeVersion    路由版本（快照内单元 RouteVersion；不可用态沿用快照/单元版本）
 * @param availability    显式可用性判定
 */
public record ZoneRoute(int zoneId, int zoneUnitId, String peer, String releaseGroup,
                        long ownerEpoch, String minClientAsset, String minClientVersion,
                        long routeVersion, Availability availability) {

    /** 路由可用性：可用 / HOLD 快速拒绝 / 明确不可用（非 ACTIVE、缺行、快照超期）。 */
    public enum Availability {
        AVAILABLE,
        HELD,
        UNAVAILABLE
    }

    public ZoneRoute {
        if (zoneId <= 0) {
            throw new IllegalArgumentException("zoneId 必须为正：" + zoneId);
        }
        if (zoneUnitId < 0) {
            throw new IllegalArgumentException("zoneUnitId 不能为负：" + zoneUnitId);
        }
        if (availability == null) {
            throw new IllegalArgumentException("availability 不能为空");
        }
        peer = peer == null ? "" : peer.trim();
        releaseGroup = releaseGroup == null ? "" : releaseGroup.trim();
        minClientAsset = minClientAsset == null ? "" : minClientAsset.trim();
        minClientVersion = minClientVersion == null ? "" : minClientVersion.trim();
        if (ownerEpoch < 0) {
            throw new IllegalArgumentException("ownerEpoch 不能为负：" + ownerEpoch);
        }
        if (routeVersion < 0) {
            throw new IllegalArgumentException("routeVersion 不能为负：" + routeVersion);
        }
        if (availability == Availability.AVAILABLE) {
            if (peer.isEmpty()) {
                throw new IllegalArgumentException("可用路由必须给出 peer：" + zoneId);
            }
            if (releaseGroup.isEmpty()) {
                throw new IllegalArgumentException("可用路由必须给出 releaseGroup：" + zoneId);
            }
        }
    }

    public static ZoneRoute available(int zoneId, int zoneUnitId, String peer, String releaseGroup,
                                      long ownerEpoch, String minClientAsset, String minClientVersion,
                                      long routeVersion) {
        return new ZoneRoute(zoneId, zoneUnitId, peer, releaseGroup, ownerEpoch, minClientAsset,
                minClientVersion, routeVersion, Availability.AVAILABLE);
    }

    public static ZoneRoute held(int zoneId, int zoneUnitId, String peer, String releaseGroup,
                                 long ownerEpoch, String minClientAsset, String minClientVersion,
                                 long routeVersion) {
        return new ZoneRoute(zoneId, zoneUnitId, peer, releaseGroup, ownerEpoch, minClientAsset,
                minClientVersion, routeVersion, Availability.HELD);
    }

    public static ZoneRoute unavailable(int zoneId, int zoneUnitId, long routeVersion) {
        return new ZoneRoute(zoneId, zoneUnitId, "", "", 0L, "", "", routeVersion,
                Availability.UNAVAILABLE);
    }

    public boolean available() {
        return availability == Availability.AVAILABLE;
    }

    /** 不可用（含 HELD）一律按缺 peer 处理；HELD 由调用方先按 {@link #held()} 给出专门错误码。 */
    public boolean peerMissing() {
        return !available();
    }

    public boolean held() {
        return availability == Availability.HELD;
    }

    public boolean requiresClientGate() {
        return !minClientAsset.isEmpty() || !minClientVersion.isEmpty();
    }

    /**
     * 客户端是否满足本路由的门槛。
     *
     * <p>{@code minClientAsset} 按 buildId 字典序比较（与客户端 {@code shellSatisfies} 同口径）；
     * {@code minClientVersion} 按语义化版本比较。门槛字段为空时不要求（仅配置化开发目录会出现）。
     */
    public boolean clientSatisfiedBy(String clientVersion, String clientAssetBuild) {
        return ClientVersionGate.satisfies(minClientAsset, minClientVersion, clientAssetBuild,
                clientVersion);
    }
}