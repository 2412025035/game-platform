package com.zyd.game.gm.canary;

import java.util.List;
import java.util.Map;

import com.zyd.game.gm.asset.AssetReleaseStore;

/**
 * GM 灰度观测看板视图（S1 §3.3）：一页汇总登录组、资源组、客户端指标、风控按组统计。
 *
 * <p>字段名与设计文档对齐：{@code loginGroups} / {@code riskGroups} / {@code assetMatrix} /
 * {@code clientMetrics} / {@code serverReleaseGroups} / {@code rollbackActions}。
 * 缺源时对应区块带 {@code enabled=false} 与 {@code error} 文案，不抛 500。
 */
public record CanaryDashboardView(long generatedAtMs, int windowHours, String loginMetricsError,
                                  List<LoginGroupStats> loginGroups, List<ClientMetricGroup> clientMetrics,
                                  RiskGroupSection riskGroups, AssetMatrixSection assetMatrix,
                                  ServerReleaseSection serverReleaseGroups,
                                  List<RollbackActionView> rollbackActions) {

    /** 一个环境下一个账号灰度组的登录指标（来自 loginserver {@code /internal/metrics/groups}）。 */
    public record LoginGroupStats(int envId, String canaryGroup, long zoneListTotal, long zoneListFailed,
                                  double zoneListFailureRate, long chooseTotal, long chooseOk,
                                  long chooseRejected, long chooseFailed, double chooseFailureRate,
                                  Map<String, Long> rejectedReasons, Map<String, Long> failedReasons) {
    }

    /** 一个 (env, canaryGroup, assetGroup, shellBuildId) 的客户端上报汇总（S1 §3.2）。 */
    public record ClientMetricGroup(int envId, String canaryGroup, String assetGroup, String shellBuildId,
                                    long reports, Map<String, Long> counters, Map<String, Long> scenarios,
                                    Map<String, String> appBuildIds) {
    }

    /** 风控按组统计（复用 {@code GmRiskService.stats(windowHours).groups()}）。 */
    public record RiskGroupSection(boolean enabled, String error, Map<String, Long> deniesByGroup,
                                   Map<String, Long> appealsByGroup, Map<String, Long> falsePositivesByGroup,
                                   Map<String, Long> reviewsByGroup) {

        public static RiskGroupSection unavailable(String error) {
            return new RiskGroupSection(false, error == null ? "" : error,
                    Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    /** 客户端资源矩阵（复用 {@code AssetReleaseStore.matrix()}）。 */
    public record AssetMatrixSection(boolean enabled, String error, String defaultGroup,
                                     AssetReleaseStore.GroupEntry shell,
                                     Map<String, Map<String, AssetReleaseStore.GroupEntry>> apps) {

        public static AssetMatrixSection unavailable(String error) {
            return new AssetMatrixSection(false, error == null ? "" : error, "default", null, Map.of());
        }
    }

    /**
     * 服务端 {@code release_group} 维度（M3）：未就绪时 {@code enabled=false} 且列表为空。
     */
    public record ServerReleaseSection(boolean enabled, List<Map<String, Object>> groups, String note) {
    }

    /**
     * 各维度回滚入口说明（写操作要求 {@code GM_OPERATOR} 且写审计）。
     *
     * @param executable 当前部署是否可直接执行（false = 需改配置 / 对应能力未启用）
     */
    public record RollbackActionView(String dimension, String target, String action, String method, String path,
                                     String requiredRole, boolean executable, String description) {
    }
}
