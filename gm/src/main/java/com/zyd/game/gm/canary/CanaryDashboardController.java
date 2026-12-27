package com.zyd.game.gm.canary;

import java.time.Clock;

import com.zyd.game.gm.asset.AssetReleaseStore;
import com.zyd.game.gm.risk.GmRiskService;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * GM 灰度观测看板与回滚接口（S1 §3.3 / §3.4）。
 *
 * <table>
 * <caption>接口一览</caption>
 * <tr><th>方法</th><th>路径</th><th>角色</th><th>作用</th></tr>
 * <tr><td>GET</td><td>{@code /api/gm/canary/dashboard}</td><td>{@code GM_VIEWER}</td><td>按组版本/失败率/回滚入口汇总</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/canary/rollback/login}</td><td>{@code GM_OPERATOR}</td><td>关闭登录侧灰度分流（写审计）</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/canary/rollback/asset}</td><td>{@code GM_OPERATOR}</td><td>资源组指回旧版本（写发布流水）</td></tr>
 * </table>
 *
 * <p>看板缺源（风控/资源发布未启用、loginserver 指标拉取失败）时降级展示，不返回 500。
 * 写操作身份来自 {@link Authentication}，请求体里的身份一律不信。
 */
@RestController
@RequestMapping("/api/gm/canary")
public class CanaryDashboardController {

    private final CanaryDashboardService service;

    public CanaryDashboardController(CanaryDashboardService service) {
        this.service = service;
    }

    /** 一页汇总：登录组、客户端指标、风控按组、资源矩阵、服务端占位、回滚入口。 */
    @GetMapping("/dashboard")
    public CanaryDashboardView dashboard(@RequestParam(name = "windowHours", defaultValue = "24") int windowHours) {
        return service.dashboard(windowHours);
    }

    /** 登录维度回滚：关闭登录侧灰度分流（等价 login.canary.enabled=false）。 */
    @PostMapping("/rollback/login")
    public CanaryDashboardService.LoginRollbackResult rollbackLogin(
            @RequestBody(required = false) RollbackLoginRequest request, Authentication authentication) {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求体（reason 必填）");
        }
        return service.rollbackLogin(operator, request.envId(), request.reason());
    }

    /** 资产维度回滚：把目标组清单指回旧版本组（等同 promote + force 覆盖）。 */
    @PostMapping("/rollback/asset")
    public AssetReleaseStore.ReleaseResult rollbackAsset(
            @RequestBody(required = false) RollbackAssetRequest request, Authentication authentication) {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求体（appId / fromGroup / toGroup 必填）");
        }
        return service.rollbackAsset(operator, request.appId(), request.fromGroup(), request.toGroup(),
                request.force(), request.reason());
    }

    private static String requireOperator(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "必须由已认证的操作员发起");
        }
        return authentication.getName();
    }

    /** 登录回滚请求体：{@code envId} 为空 = 全部环境。 */
    public record RollbackLoginRequest(Integer envId, String reason) {
    }

    /** 资源回滚请求体（语义同 {@code /api/gm/asset-release/promote}）。 */
    public record RollbackAssetRequest(String appId, String fromGroup, String toGroup, boolean force, String reason) {
    }

    /** 装配：指标拉取/回滚客户端优先按配置；风控与资源发布按是否启用可选注入。 */
    @Configuration
    @EnableConfigurationProperties(CanaryDashboardProperties.class)
    public static class Config {

        @Bean
        public LoginMetricsFetcher loginMetricsFetcher(CanaryDashboardProperties properties) {
            return new HttpLoginMetricsFetcher(properties.loginMetricsUrl(), properties.timeoutMs());
        }

        @Bean
        public LoginRollbackClient loginRollbackClient(CanaryDashboardProperties properties) {
            return new HttpLoginRollbackClient(properties.loginRollbackUrl(), properties.timeoutMs());
        }

        @Bean
        public ServerReleaseMetricsFetcher serverReleaseMetricsFetcher(CanaryDashboardProperties properties) {
            return new PrometheusServerReleaseMetricsFetcher(properties.prometheusUrl(), properties.timeoutMs());
        }

        @Bean
        public CanaryDashboardService canaryDashboardService(
                CanaryDashboardProperties properties,
                ObjectProvider<GmRiskService> riskServiceProvider,
                ObjectProvider<AssetReleaseStore> assetReleaseStoreProvider,
                LoginMetricsFetcher loginMetricsFetcher,
                LoginRollbackClient loginRollbackClient,
                ServerReleaseMetricsFetcher serverReleaseMetricsFetcher) {
            GmRiskService riskService = riskServiceProvider.getIfAvailable();
            CanaryDashboardService.RiskGroupSource riskSource = riskService == null
                    ? null : windowHours -> riskService.stats(windowHours).groups();
            AssetReleaseStore assetReleaseStore = assetReleaseStoreProvider.getIfAvailable();
            return new CanaryDashboardService(properties, riskSource, assetReleaseStore,
                    loginMetricsFetcher, loginRollbackClient, serverReleaseMetricsFetcher, Clock.systemUTC());
        }
    }
}
