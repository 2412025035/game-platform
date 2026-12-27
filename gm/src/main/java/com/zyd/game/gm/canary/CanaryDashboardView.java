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
     * 服务端 {@code release_group} 维度（M3 §4.2）：按进程组聚合的指标统计。
     *
     * <p>数据来自 Prometheus（{@code gm.canary.prometheus-url}），按抓取侧/进程侧
     * {@code release_group} 标签聚合；未配置或拉取失败时 {@code enabled=false}、列表为空，
     * 由 {@code error} 说明原因，不让整个看板 500。
     */
    public record ServerReleaseSection(boolean enabled, String error,
                                       List<ServerReleaseGroupStats> groups, String note) {

        public static ServerReleaseSection unavailable(String error) {
            return new ServerReleaseSection(false, error == null ? "" : error, List.of(), "");
        }
    }

    /**
     * 一个服务端 {@code release_group} 在统计窗口内的指标。
     *
     * @param releaseGroup          发布组名（无标签的序列归入 {@code unknown}）
     * @param instancesTotal        该组 Prometheus target 总数
     * @param instancesUp           该组当前可达 target 数（sum of up）
     * @param activeSessions        当前活跃会话
     * @param inboundFrames         窗口内入站帧（increase）
     * @param requestsRejected      窗口内背压拒绝数
     * @param rpcCalls              窗口内 RPC 调用数
     * @param rpcFailures           窗口内 RPC 失败数
     * @param configReloadFailures  窗口内配置刷新失败数
     * @param rejectRate            背压拒绝率 = requestsRejected / inboundFrames
     * @param rpcFailureRate        RPC 失败率 = rpcFailures / rpcCalls
     * @param averageRequestSeconds 平均请求分发耗时（秒；没有直方图桶，不是 P99）
     */
    public record ServerReleaseGroupStats(String releaseGroup, long instancesTotal, long instancesUp,
                                          long activeSessions, double inboundFrames, double requestsRejected,
                                          double rpcCalls, double rpcFailures, double configReloadFailures,
                                          double rejectRate, double rpcFailureRate,
                                          double averageRequestSeconds) {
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
