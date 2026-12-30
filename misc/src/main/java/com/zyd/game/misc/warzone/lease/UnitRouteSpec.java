package com.zyd.game.misc.warzone.lease;

/**
 * 控制面写路由时显式提供的路由元数据（M2 终态）。
 *
 * <p>{@code peerHostPort} 不在请求里自报：控制面按目标 owner 节点从资源库
 * {@code nodeconfig.PeerHostPort} 读取，保证与部署逐字一致；本对象只承载发布方显式选择的
 * 进程组与客户端门槛。
 *
 * @param releaseGroup     进程组（发布组）名（必填）
 * @param minClientAsset   最低客户端外壳 build（必填，按 buildId 字典序比较）
 * @param minClientVersion 最低客户端版本（语义化版本；空串 = 不限制版本）
 */
public record UnitRouteSpec(String releaseGroup, String minClientAsset, String minClientVersion) {

    public UnitRouteSpec {
        releaseGroup = requireText(releaseGroup, "releaseGroup");
        minClientAsset = requireText(minClientAsset, "minClientAsset");
        minClientVersion = minClientVersion == null ? "" : minClientVersion.trim();
    }

    private static String requireText(String value, String name) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(name + " 不能为空");
        }
        return value.trim();
    }
}
