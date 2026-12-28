package com.zyd.game.loginserver.zone;

import com.zyd.game.loginserver.LoginProperties;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 区服目录的<b>只读查询</b>（P2 第一版：配置化目录）。
 *
 * <p><b>为什么先做配置化而不是直接接资源库</b>：登录链路的正确性（选服 → 签发 → 写位置）
 * 与目录来源无关，先把它固定下来，再接真实目录就不会「同时怀疑两件事」。
 * 接资源库时只换实现，接口不变（见 archive/plans/done/login-gateway-plan.md §4.2 / P2）。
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
     * 解析选服 RPC 应发往哪个单元/owner。
     *
     * <p>默认实现只适用于没有额外合服记录的静态目录：peer 由每个区服的可选配置决定，
     * 未配置时沿用 {@code login.account.peer}。资源库目录会覆盖它并应用合服重定向。
     */
    default Optional<ZoneRoute> route(int zoneId) {
        return find(zoneId).map(zone -> {
            String peer = zone.peer();
            // 静态配置的空 peer = 沿用 login.account.peer；资源库加载器会显式填空串表示缺路由。
            return new ZoneRoute(zoneId, zone.zoneUnitId(),
                    peer == null || peer.isBlank() ? ZoneRoute.USE_DEFAULT_PEER : peer.trim());
        });
    }
}
