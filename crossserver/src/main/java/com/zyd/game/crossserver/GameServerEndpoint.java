package com.zyd.game.crossserver;

import java.util.Objects;

/**
 * 一台游戏服的 gRPC 地址（跨服回源的目标）。
 *
 * <p><b>为什么单独一个类型而不是两个参数</b>：{@code host} 与 {@code port} 必须一起校验
 * （空 host 或越界端口在调用时才炸，而现象是 {@code UNAVAILABLE}，看不出是配置写错）。
 *
 * @param host 主机名或 IP（不能为空）
 * @param port 端口（1..65535）
 */
public record GameServerEndpoint(String host, int port) {

    public GameServerEndpoint {
        Objects.requireNonNull(host, "host");
        String trimmed = host.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("游戏服地址的 host 不能为空");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("游戏服地址的 port 越界（1..65535）：" + port
                    + "（host=" + trimmed + "）");
        }
        host = trimmed;
    }

    /**
     * 解析 {@code host:port}。
     *
     * @throws IllegalArgumentException 格式不对或端口越界（消息里带原串，便于定位是哪一行配置）
     */
    public static GameServerEndpoint parse(String text) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("游戏服地址不能为空（格式 host:port）");
        }
        String raw = text.trim();
        int colon = raw.lastIndexOf(':');
        if (colon <= 0 || colon == raw.length() - 1) {
            throw new IllegalArgumentException("游戏服地址必须是 host:port，实际「" + raw + "」");
        }
        String host = raw.substring(0, colon);
        String portText = raw.substring(colon + 1).trim();
        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("游戏服地址的端口不是整数：「" + raw + "」", e);
        }
        return new GameServerEndpoint(host, port);
    }

    /** 日志与报错用的表示。 */
    public String address() {
        return host + ":" + port;
    }
}
