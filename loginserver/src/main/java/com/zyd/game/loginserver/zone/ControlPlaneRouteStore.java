package com.zyd.game.loginserver.zone;

import com.zyd.game.misc.warzone.lease.UnitRouteSnapshot;

/**
 * 控制面路由快照读取口（M2）。
 *
 * <p><b>没有静态模式</b>：表不存在、零行、任一单元缺路由行或字段非法都直接抛错，
 * 调用方（启动期目录装配）必须失败；运行期刷新失败保留上一份并在超 TTL 后 fail-closed。
 */
public interface ControlPlaneRouteStore {

    /**
     * 读取一次控制面路由快照。
     *
     * @param loadedAtMs 本次成功加载时刻（数据面时钟），用于 TTL 超期判定
     * @return 非空快照（{@code routeVersion > 0}）
     */
    UnitRouteSnapshot load(long loadedAtMs);
}
