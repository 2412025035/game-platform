package com.zyd.game.gm.asset;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 客户端资源发布的配置（{@code gm.asset-release.*}）。
 *
 * <p><b>默认关闭</b>：{@code enabled=true} 时才注册接口；它需要 GM 进程能读到客户端发布目录，
 * 不是每个部署都有（与风控审核台同一约定：关闭时接口 404）。
 *
 * @param enabled      是否启用
 * @param root         发布根目录（即 {@code gen-hotupdate} 的 {@code --out}，内含 {@code manifest.json}
 *                     与 {@code apps/<appId>/g/<group>/manifest.json}）
 * @param defaultGroup 默认组名（与客户端 / 风控的 default 一致）
 */
@ConfigurationProperties(prefix = "gm.asset-release")
public record AssetReleaseProperties(boolean enabled, String root, String defaultGroup) {

    public static final String DEFAULT_GROUP = "default";

    public AssetReleaseProperties {
        if (defaultGroup == null || defaultGroup.isBlank()) {
            defaultGroup = DEFAULT_GROUP;
        }
        if (root != null) {
            root = root.trim();
        }
        if (defaultGroup != null && !defaultGroup.matches("[A-Za-z0-9_.-]{1,32}")) {
            throw new IllegalArgumentException("gm.asset-release.default-group 形态非法：[A-Za-z0-9_.-]{1,32}");
        }
    }
}
