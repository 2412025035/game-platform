package com.zyd.game.misc.warzone.lease;

/**
 * 控制面路由快照中的单个合服单元（M2 终态）。
 *
 * <p>字段来源：{@code OwnerNodeId / OwnerEpoch / State} 以 {@code game_unit_lease} 为准；
 * {@code ReleaseGroup / PeerHostPort / MinClientAsset / MinClientVersion / Held / RouteVersion / TtlMs}
 * 来自 {@code control_plane_unit_route}（与租约同事务维护）。两份数据合成一份契约后，
 * 登录网关只按本对象判定，不再读取静态 {@code ZoneUnit.NodeId} 或 {@code nodeconfig.PeerHostPort}。
 *
 * <p><b>失败语义</b>：{@link #held()} 为 true 时网关快速拒绝 {@code SERVICE_HELD}；
 * {@link UnitLeaseState} 非 {@code ACTIVE} 时该单元不可选路；缺行或超 TTL 由快照层 fail-closed，
 * 不回落任何静态 peer。
 *
 * @param zoneUnitId       合服单元 id
 * @param ownerNodeId      当前 owner 节点 id
 * @param ownerEpoch       归属代次（与 {@code game_unit_lease.OwnerEpoch} 一致）
 * @param state            租约状态（ACTIVE / DRAINING / FLUSHED / FENCED）
 * @param releaseGroup     进程组（发布组）名
 * @param peerHostPort     owner 节点互调地址（与 {@code nodeconfig.PeerHostPort} 一致）
 * @param held             HOLD 快速拒绝标记（不改变租约归属）
 * @param minClientAsset   最低客户端外壳 build（必填，按 buildId 字典序比较）
 * @param minClientVersion 最低客户端版本（语义化版本；空串 = 不限制版本）
 * @param routeVersion     路由版本：每次归属/门槛/状态变化 +1
 * @param ttlMs            本控制面快照有效期（毫秒）；超期 fail-closed
 * @param updatedAtMs      最后更新时刻
 */
public record UnitRoute(int zoneUnitId, int ownerNodeId, long ownerEpoch, UnitLeaseState state,
                        String releaseGroup, String peerHostPort, boolean held,
                        String minClientAsset, String minClientVersion, long routeVersion,
                        long ttlMs, long updatedAtMs) {

    public UnitRoute {
        if (zoneUnitId <= 0) {
            throw new IllegalArgumentException("zoneUnitId 必须为正：" + zoneUnitId);
        }
        if (ownerNodeId < 0) {
            throw new IllegalArgumentException("ownerNodeId 不能为负：" + ownerNodeId);
        }
        if (ownerEpoch < 0) {
            throw new IllegalArgumentException("ownerEpoch 不能为负：" + ownerEpoch);
        }
        if (state == null) {
            throw new IllegalArgumentException("state 不能为空");
        }
        releaseGroup = requireText(releaseGroup, "releaseGroup");
        peerHostPort = requireText(peerHostPort, "peerHostPort");
        minClientAsset = requireText(minClientAsset, "minClientAsset");
        minClientVersion = minClientVersion == null ? "" : minClientVersion.trim();
        if (routeVersion <= 0) {
            throw new IllegalArgumentException("routeVersion 必须为正：" + routeVersion);
        }
        if (ttlMs <= 0) {
            throw new IllegalArgumentException("ttlMs 必须为正：" + ttlMs);
        }
        if (updatedAtMs < 0) {
            throw new IllegalArgumentException("updatedAtMs 不能为负：" + updatedAtMs);
        }
    }

    private static String requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        return value.trim();
    }

    /** 是否处于可服务态：非 HOLD、租约 ACTIVE、peer 明确存在。 */
    public boolean available() {
        return !held && state == UnitLeaseState.ACTIVE && !peerHostPort.isBlank();
    }
}
