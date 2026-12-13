package com.zyd.game.loginserver.zone;

/**
 * 选服 RPC 的内部路由结果，不直接暴露给 HTTP 客户端。
 *
 * @param zoneId     客户端请求的原始区号（可能是已合服老区）
 * @param zoneUnitId 合服记录解析后的最终目标单元；未知时为请求区服自身的单元
 * @param peer       目标 owner 的互调地址；{@code null} 表示沿用默认 account peer，
 *                   空串表示目录知道该单元但没有可用 peer（必须报路由不可用，不能回落默认节点）
 */
public record ZoneRoute(int zoneId, int zoneUnitId, String peer) {

    public static final String USE_DEFAULT_PEER = null;

    public static ZoneRoute defaultPeer(int zoneId, int zoneUnitId) {
        return new ZoneRoute(zoneId, zoneUnitId, USE_DEFAULT_PEER);
    }

    public static ZoneRoute unavailable(int zoneId, int zoneUnitId) {
        return new ZoneRoute(zoneId, zoneUnitId, "");
    }

    public boolean peerMissing() {
        return peer != null && peer.isBlank();
    }
}
