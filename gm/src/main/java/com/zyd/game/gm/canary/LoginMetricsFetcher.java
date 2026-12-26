package com.zyd.game.gm.canary;

import java.util.List;

/**
 * 拉取 loginserver 按组指标（S1 §3.1/§3.2）的抽象；实现必须不抛异常，失败走 {@link LoginMetricsSnapshot#empty}。
 */
@FunctionalInterface
public interface LoginMetricsFetcher {

    LoginMetricsSnapshot fetch();

    /**
     * 一次拉取结果。
     *
     * @param available     是否成功拿到数据
     * @param error         失败说明（成功时为空串）
     * @param loginGroups   登录按组计数
     * @param clientMetrics 客户端按组上报聚合
     */
    record LoginMetricsSnapshot(boolean available, String error,
                                List<CanaryDashboardView.LoginGroupStats> loginGroups,
                                List<CanaryDashboardView.ClientMetricGroup> clientMetrics) {

        public static LoginMetricsSnapshot empty(String error) {
            return new LoginMetricsSnapshot(false, error == null ? "" : error, List.of(), List.of());
        }
    }
}
