package com.zyd.game.login;

import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 网关配置（{@code login.*}）。
 *
 * <p><b>缺配置的表现必须是启动失败并指名是哪一项</b>，而不是静默降级：
 * 没有 Redis 就签不出会话，没有区服目录就选不了服。
 *
 * @param session 会话凭证
 * @param redis   会话 Redis（与游戏服共享同一实例，节点名 {@code session}）
 * @param zones   区服目录（P2 第一版：配置化只读目录；接资源库是后续阶段）
 * @param account 内部契约对端（账号/用户解析）
 */
@ConfigurationProperties(prefix = "login")
public record LoginProperties(Session session, Redis redis, List<Zone> zones, Account account) {

    public LoginProperties {
        zones = zones == null ? List.of() : List.copyOf(zones);
    }

    /**
     * @param ttlSeconds 会话有效期（秒）；与游戏服的 24 小时一致
     */
    public record Session(int ttlSeconds) {
    }

    /**
     * @param name 节点别名，必须是 {@code session}（与游戏服同一节点）
     * @param host Redis 地址
     * @param port Redis 端口
     */
    public record Redis(String name, String host, int port, int maxTotal, int maxIdle, long maxWaitMillis,
                        int connectionTimeoutMs, int soTimeoutMs) {
    }

    /**
     * 一个可登录的区服。
     *
     * @param zoneId     逻辑区服 id
     * @param zoneUnitId 合服单元 id（写进位置值）
     * @param name       展示名
     * @param hostPort   对外地址 {@code host:port}
     * @param open       是否开放（false = 维护/未开，列表里展示但不可选）
     */
    public record Zone(int zoneId, int zoneUnitId, String name, String hostPort, boolean open) {
    }

    /**
     * @param peer    游戏服地址 {@code host:port}
     * @param token   互调口令（对端配了 userCall.token 时必须一致）
     * @param deadlineMs 单次调用超时
     */
    public record Account(String peer, String token, long deadlineMs) {
    }

    /** 可登录区服（保持配置顺序）。 */
    public List<Zone> openZones() {
        List<Zone> result = new ArrayList<>();
        for (Zone zone : zones) {
            if (zone.open()) {
                result.add(zone);
            }
        }
        return result;
    }
}
