package com.zyd.game.crossserver;

import java.util.Map;
import java.util.Optional;

/**
 * 「某个区服的回源地址是什么」。
 *
 * <p><b>为什么是端口而不是直接查区服目录</b>：跨服进程不持有玩家分片库，也不该为了一个地址
 * 去连 {@code ZoneConfig}（那是发布角色的数据源）。真正的地址最终来自服务注册 / 配置，
 * 这里只留一个可替换的判定点：进程内用配置表，将来换成注册中心只改这一处。
 *
 * <p><b>查不到就返回空，不要回一个默认地址</b>：把邮件投到错的游戏服比投不出去更难查
 * （收件箱里没有、日志里也没有）。调用方据此走「不可达」分支。
 *
 * <p><b>并发</b>：实现必须线程安全（多个 Actor 并发回源）。
 */
public interface GameServerEndpoints {

    /** 某区服的地址；未配置返回空。 */
    Optional<GameServerEndpoint> of(int zoneId);

    /** 空目录：任何区服都查不到（单机联调 / 用例）。 */
    static GameServerEndpoints empty() {
        return zoneId -> Optional.empty();
    }

    /** 由一张静态表构造：未列出的区服退回 {@code fallback}（为空则不退回）。 */
    static GameServerEndpoints of(Map<Integer, GameServerEndpoint> byZone, GameServerEndpoint fallback) {
        Map<Integer, GameServerEndpoint> snapshot = Map.copyOf(byZone);
        return zoneId -> {
            GameServerEndpoint endpoint = snapshot.get(zoneId);
            if (endpoint != null) {
                return Optional.of(endpoint);
            }
            return Optional.ofNullable(fallback);
        };
    }
}
