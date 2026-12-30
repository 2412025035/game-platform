package com.zyd.game.loginserver.zone;

import com.zyd.game.loginserver.LoginProperties;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 区服目录的<b>只读查询</b>（含路由快照来源）。
 *
 * <p><b>不提供写入</b>：目录属于区服管理，网关只读。
 */
public interface ZoneDirectory {

    /** 全部区服（保持稳定顺序）。 */
    List<LoginProperties.Zone> all();

    /** 按 id 取；不存在返回空（调用方必须显式处理，不能退化成「第一个服」）。 */
    Optional<LoginProperties.Zone> find(int zoneId);

    /**
     * 按 id 取<b>可登录</b>的区服。
     *
     * @return 存在且开放时返回；不存在 / 未开放返回空
     */
    default Optional<LoginProperties.Zone> findOpen(int zoneId) {
        return find(zoneId).filter(LoginProperties.Zone::open);
    }

    /**
     * 满员区服 id 快照（来自权威累计计数 + 区服注册上限配置）；未知/未启用时为空集。
     *
     * <p>只用于 {@code /zones} 展示：{@code /choose} 仍由 owner 判定（已有角色不受上限影响）。
     */
    default Set<Integer> registerFullZoneIds() {
        return Set.of();
    }

    /**
     * 解析选服 RPC 应发往哪个单元/owner。不存在默认 peer 回落：不可用必须显式返回
     * {@link ZoneRoute#unavailable(int, int, long)} / {@link ZoneRoute#held}。
     */
    Optional<ZoneRoute> route(int zoneId);

    /** 本次路由快照的版本（配置化目录固定为 1）。 */
    long routeVersion();
}