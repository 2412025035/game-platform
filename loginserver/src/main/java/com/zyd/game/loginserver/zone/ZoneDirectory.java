package com.zyd.game.loginserver.zone;

import java.util.List;
import java.util.Optional;

import com.zyd.game.loginserver.LoginProperties;

/**
 * 区服目录的<b>只读查询</b>（P2 第一版：配置化目录）。
 *
 * <p><b>为什么先做配置化而不是直接接资源库</b>：登录链路的正确性（选服 → 签发 → 写位置）
 * 与目录来源无关，先把它固定下来，再接真实目录就不会「同时怀疑两件事」。
 * 接资源库时只换实现，接口不变（见 docs/login-gateway-plan.md §4.2 / P2）。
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
}
