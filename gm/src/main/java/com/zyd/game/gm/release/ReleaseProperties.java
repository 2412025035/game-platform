package com.zyd.game.gm.release;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 服务端统一发布状态机的配置（{@code gm.release.*}）。
 *
 * <p><b>默认关闭</b>：{@code enabled=true} 时才注册接口（与客户端资源发布同一约定：关闭时 404）。
 * 开启后 {@code root} 必填：它需要 GM 进程能读写一个持久化目录（状态 + 审计流水）。
 *
 * @param enabled 是否启用
 * @param root    发布状态与审计流水目录（含 {@code releases.json} 与 {@code release-audit.jsonl}）
 */
@ConfigurationProperties(prefix = "gm.release")
public record ReleaseProperties(boolean enabled, String root) {

    public ReleaseProperties {
        root = root == null ? "" : root.trim();
    }
}
