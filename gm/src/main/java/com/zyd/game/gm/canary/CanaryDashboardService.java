package com.zyd.game.gm.canary;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import com.zyd.game.gm.asset.AssetReleaseStore;
import com.zyd.game.gm.risk.GmRiskService;
import com.zyd.game.gm.security.GmSecurityConfig;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * GM 灰度看板与回滚的聚合服务（S1 §3.3 / §3.4）。
 *
 * <p><b>缺源降级</b>：风控未启用、资源发布未启用、loginserver 指标拉不到时，
 * 对应区块返回空数据 + 说明，不让整个看板 500。
 *
 * <p><b>回滚写审计</b>：资产回滚复用 {@link AssetReleaseStore#promote} 写发布流水；
 * 登录回滚先写回滚流水（失败即拒绝执行，避免静默切换），成功后补一条结果流水。
 */
public final class CanaryDashboardService {

    /** 风控按组统计来源（默认包装 {@code GmRiskService.stats(hours).groups()}）。 */
    @FunctionalInterface
    public interface RiskGroupSource {
        GmRiskService.GroupStats groups(int windowHours);
    }

    private final CanaryDashboardProperties properties;
    private final RiskGroupSource riskGroups;
    private final AssetReleaseStore assetReleaseStore;
    private final LoginMetricsFetcher loginMetricsFetcher;
    private final LoginRollbackClient loginRollbackClient;
    private final ServerReleaseMetricsFetcher serverReleaseMetricsFetcher;
    private final Clock clock;

    public CanaryDashboardService(CanaryDashboardProperties properties, RiskGroupSource riskGroups,
                                  AssetReleaseStore assetReleaseStore, LoginMetricsFetcher loginMetricsFetcher,
                                  LoginRollbackClient loginRollbackClient,
                                  ServerReleaseMetricsFetcher serverReleaseMetricsFetcher, Clock clock) {
        this.properties = properties == null ? CanaryDashboardProperties.defaults() : properties;
        this.riskGroups = riskGroups;
        this.assetReleaseStore = assetReleaseStore;
        this.loginMetricsFetcher = loginMetricsFetcher;
        this.loginRollbackClient = loginRollbackClient;
        this.serverReleaseMetricsFetcher = serverReleaseMetricsFetcher;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    // ---------------------------------------------------------------- 看板

    public CanaryDashboardView dashboard(int windowHours) {
        int hours = windowHours <= 0 ? 24 : Math.min(windowHours, 720);
        LoginMetricsFetcher.LoginMetricsSnapshot snapshot = fetchLoginMetrics();
        return new CanaryDashboardView(clock.millis(), hours,
                snapshot.available() ? "" : snapshot.error(),
                snapshot.loginGroups(), snapshot.clientMetrics(),
                riskSection(hours), assetSection(), serverReleaseSection(hours), rollbackActions());
    }

    private LoginMetricsFetcher.LoginMetricsSnapshot fetchLoginMetrics() {
        if (loginMetricsFetcher == null) {
            return LoginMetricsFetcher.LoginMetricsSnapshot.empty("未配置登录指标来源");
        }
        try {
            LoginMetricsFetcher.LoginMetricsSnapshot snapshot = loginMetricsFetcher.fetch();
            return snapshot == null ? LoginMetricsFetcher.LoginMetricsSnapshot.empty("登录指标来源返回空") : snapshot;
        } catch (RuntimeException e) {
            return LoginMetricsFetcher.LoginMetricsSnapshot.empty("登录指标不可用：" + e.getClass().getSimpleName());
        }
    }

    private CanaryDashboardView.RiskGroupSection riskSection(int windowHours) {
        if (riskGroups == null) {
            return CanaryDashboardView.RiskGroupSection.unavailable("风控审核台未启用（gm.risk.enabled=false）");
        }
        try {
            GmRiskService.GroupStats stats = riskGroups.groups(windowHours);
            if (stats == null) {
                return CanaryDashboardView.RiskGroupSection.unavailable("风控按组统计为空");
            }
            return new CanaryDashboardView.RiskGroupSection(true, "",
                    emptyIfNull(stats.deniesByGroup()), emptyIfNull(stats.appealsByGroup()),
                    emptyIfNull(stats.falsePositivesByGroup()), emptyIfNull(stats.reviewsByGroup()));
        } catch (RuntimeException e) {
            return CanaryDashboardView.RiskGroupSection.unavailable(
                    "风控按组统计不可用：" + e.getClass().getSimpleName());
        }
    }

    private CanaryDashboardView.AssetMatrixSection assetSection() {
        if (assetReleaseStore == null) {
            return CanaryDashboardView.AssetMatrixSection.unavailable(
                    "客户端资源发布未启用（gm.asset-release.enabled=false）");
        }
        try {
            return new CanaryDashboardView.AssetMatrixSection(true, "", assetReleaseStore.defaultGroup(),
                    assetReleaseStore.shell(), assetReleaseStore.matrix());
        } catch (IOException | RuntimeException e) {
            return new CanaryDashboardView.AssetMatrixSection(true,
                    "发布目录不可读：" + e.getClass().getSimpleName(), assetReleaseStore.defaultGroup(), null, Map.of());
        }
    }

    private CanaryDashboardView.ServerReleaseSection serverReleaseSection(int windowHours) {
        if (serverReleaseMetricsFetcher == null) {
            return CanaryDashboardView.ServerReleaseSection.unavailable(
                    "未配置服务端指标来源（gm.canary.prometheus-url）");
        }
        try {
            ServerReleaseMetricsFetcher.ServerReleaseSnapshot snapshot = serverReleaseMetricsFetcher.fetch(windowHours);
            if (snapshot == null) {
                return CanaryDashboardView.ServerReleaseSection.unavailable("服务端指标来源返回空");
            }
            if (!snapshot.available()) {
                return CanaryDashboardView.ServerReleaseSection.unavailable(snapshot.error());
            }
            return new CanaryDashboardView.ServerReleaseSection(true, "", snapshot.groups(),
                    "按 release_group 聚合自 Prometheus（job=" + PrometheusServerReleaseMetricsFetcher.JOB
                            + "，窗口 " + windowHours + " 小时）");
        } catch (RuntimeException e) {
            return CanaryDashboardView.ServerReleaseSection.unavailable(
                    "服务端 release_group 指标不可用：" + e.getClass().getSimpleName());
        }
    }

    private List<CanaryDashboardView.RollbackActionView> rollbackActions() {
        boolean loginExecutable = loginRollbackClient != null && loginRollbackClient.configured();
        return List.of(
                new CanaryDashboardView.RollbackActionView("login", "ALL", "DISABLE_CANARY", "POST",
                        "/api/gm/canary/rollback/login", GmSecurityConfig.ROLE_OPERATOR, loginExecutable,
                        "关闭登录侧灰度分流（等价 login.canary.enabled=false），所有账号回到 default 组"),
                new CanaryDashboardView.RollbackActionView("asset", "app/group", "PROMOTE_PREVIOUS_GROUP", "POST",
                        "/api/gm/canary/rollback/asset", GmSecurityConfig.ROLE_OPERATOR, assetReleaseStore != null,
                        "把目标组清单指回旧版本组（复用 AssetReleaseStore.promote 与发布流水审计）"),
                new CanaryDashboardView.RollbackActionView("server", "release_group", "M3_ROLLBACK_API", "POST",
                        "", GmSecurityConfig.ROLE_OPERATOR, false,
                        "服务端按 release_group 统计已接入（Prometheus）；一键回滚需 M1 控制面/发布编排，未接入时人工停扩量并回切路由"));
    }

    // ---------------------------------------------------------------- 回滚

    /** 资产维度回滚：把源组（旧版本）清单提升/指回目标组。 */
    public AssetReleaseStore.ReleaseResult rollbackAsset(String operator, String appId, String fromGroup,
                                                         String toGroup, boolean force, String reason) {
        if (assetReleaseStore == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ASSET_RELEASE_DISABLED");
        }
        String checkedReason = requireReason(reason);
        try {
            return assetReleaseStore.promote(operator, appId, fromGroup, toGroup, force, checkedReason);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "发布目录不可读：" + e.getClass().getSimpleName());
        }
    }

    /**
     * 登录维度回滚：先写审计流水再调用 loginserver 关闭灰度分流。
     *
     * <p>没有可写审计目录或写入失败时直接拒绝，不执行任何切换。
     */
    public LoginRollbackResult rollbackLogin(String operator, Integer envId, String reason) {
        String checkedReason = requireReason(reason);
        if (envId != null && envId <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "envId 必须是正整数");
        }
        Path root = journalRoot();
        if (root == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ROLLBACK_JOURNAL_NOT_CONFIGURED");
        }
        CanaryRollbackJournal journal = new CanaryRollbackJournal(root);
        String target = envId == null ? "ALL" : String.valueOf(envId);
        if (loginRollbackClient == null || !loginRollbackClient.configured()) {
            appendOrThrow(journal, operator, "login", target, "DISABLE_CANARY", checkedReason, false,
                    "NOT_CONFIGURED");
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "LOGIN_ROLLBACK_NOT_CONFIGURED");
        }
        // 先落「已受理」审计行：写不进去就不执行切换，避免无审计的静默变更。
        appendOrThrow(journal, operator, "login", target, "DISABLE_CANARY", checkedReason, false, "REQUESTED");
        try {
            loginRollbackClient.disableCanary(envId, operator, checkedReason);
        } catch (Exception e) {
            appendOrThrow(journal, operator, "login", target, "DISABLE_CANARY", checkedReason, false,
                    "FAILED:" + e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY,
                    "登录侧回滚失败：" + e.getClass().getSimpleName());
        }
        appendOrThrow(journal, operator, "login", target, "DISABLE_CANARY", checkedReason, true, "ok");
        return new LoginRollbackResult(true, envId, checkedReason, "已关闭登录侧灰度分流（账号组回到 default）");
    }

    private Path journalRoot() {
        if (properties.journalRoot() != null && !properties.journalRoot().isBlank()) {
            return Path.of(properties.journalRoot().trim());
        }
        if (assetReleaseStore != null) {
            return assetReleaseStore.root();
        }
        return null;
    }

    private void appendOrThrow(CanaryRollbackJournal journal, String operator, String dimension, String target,
                               String action, String reason, boolean ok, String result) {
        try {
            journal.append(new CanaryRollbackJournal.Entry(clock.millis(), operator, dimension, target, action,
                    reason, ok, result));
        } catch (IOException | RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "回滚审计写入失败：" + e.getClass().getSimpleName());
        }
    }

    private static String requireReason(String reason) {
        if (reason == null || reason.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "回滚原因必填");
        }
        String trimmed = reason.trim();
        return trimmed.length() <= 200 ? trimmed : trimmed.substring(0, 200);
    }

    private static Map<String, Long> emptyIfNull(Map<String, Long> map) {
        return map == null ? Map.of() : map;
    }

    /** 登录侧回滚结果。 */
    public record LoginRollbackResult(boolean ok, Integer envId, String reason, String message) {
    }
}
