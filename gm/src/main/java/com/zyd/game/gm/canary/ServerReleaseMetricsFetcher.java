package com.zyd.game.gm.canary;

import java.util.List;

/**
 * 拉取服务端 {@code release_group} 维度统计（M3 §4.2）的抽象。
 *
 * <p>实现必须不抛异常：失败走 {@link ServerReleaseSnapshot#empty(String)}，由看板降级展示。
 */
@FunctionalInterface
public interface ServerReleaseMetricsFetcher {

    ServerReleaseSnapshot fetch(int windowHours);

    /**
     * 一次拉取结果。
     *
     * @param available 是否成功拿到数据
     * @param error     失败说明（成功时为空串）
     * @param groups    按 {@code release_group} 聚合的统计（按组名排序）
     */
    record ServerReleaseSnapshot(boolean available, String error,
                                 List<CanaryDashboardView.ServerReleaseGroupStats> groups) {

        public static ServerReleaseSnapshot empty(String error) {
            return new ServerReleaseSnapshot(false, error == null ? "" : error, List.of());
        }
    }
}
