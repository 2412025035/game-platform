package com.zyd.game.gm.warzone;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 战区工作台配置（{@code gm.warzone}）。
 *
 * <p><b>默认关闭</b>：{@code enabled=false}（或整个块不写）时接口不注册，请求得到 404 ——
 * 明确说「没有这个功能」，而不是「接口在、静默不生效」。
 *
 * <p><b>开启后必须给控制面地址</b>：{@code control.host}/{@code control.port} 缺失时
 * 启动期失败（见 {@code GmWarZoneConfig}）。没有控制面就等于没有任何可查/可改的东西。
 *
 * @param enabled      是否启用（默认 false）
 * @param control      控制面 gRPC 地址
 * @param deadlineMs   单次调用超时（默认 5000）
 * @param historyLimit 版本列表默认返回条数（默认 50）
 */
@ConfigurationProperties("gm.warzone")
public record GmWarZoneProperties(boolean enabled, Control control, long deadlineMs, int historyLimit) {

    /**
     * 控制面 gRPC 地址（与 {@code server-rpc} 的发布角色监听端口一致）。
     *
     * @param host 控制面主机名或 IP（不能是空串：空串会被当成「没配」，见类注释）
     * @param port 控制面 gRPC 端口（即发布角色监听的那个端口）
     */
    public record Control(String host, int port) {

        public Control {
            if (host != null && host.isBlank()) {
                throw new IllegalArgumentException("gm.warzone.control.host 不能是空串（要么不配 enabled，要么给地址）");
            }
        }
    }

    public GmWarZoneProperties {
        deadlineMs = deadlineMs <= 0 ? 5_000L : deadlineMs;
        historyLimit = historyLimit <= 0 ? 50 : historyLimit;
    }
}
