package com.zyd.game.loginserver.api;

import java.util.ArrayList;
import java.util.List;

import com.zyd.game.loginserver.audit.GroupMetrics;
import com.zyd.game.loginserver.env.LoginEnvironment;
import com.zyd.game.loginserver.env.LoginEnvironmentRegistry;
import com.zyd.game.loginserver.zone.CanaryRouter;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 内部只读/控制接口（S1）：供 GM 拉取按组指标与执行登录侧一键回滚。
 *
 * <p>与 {@code /login/**} 不同，这些路径面向受控管理网络：
 * <ul>
 *   <li>{@code GET /internal/metrics/groups}：各环境当前窗口的登录按组计数 + 客户端上报聚合；</li>
 *   <li>{@code POST /internal/canary/rollback}：运行时关闭灰度分流（等价 {@code login.canary.enabled=false}）。</li>
 * </ul>
 */
@RestController
public class InternalCanaryController {

    private static final Logger LOG = LoggerFactory.getLogger("login.audit");

    private final LoginEnvironmentRegistry registry;

    public InternalCanaryController(LoginEnvironmentRegistry registry) {
        this.registry = registry;
    }

    /** 各环境的按组指标快照。 */
    @GetMapping("/internal/metrics/groups")
    public InternalMetricsView groupMetrics() {
        List<EnvironmentMetrics> environments = new ArrayList<>();
        long generatedAtMs = 0L;
        for (LoginEnvironment env : registry.all()) {
            GroupMetrics metrics = env.groupMetrics();
            if (metrics == null) {
                continue;
            }
            GroupMetrics.Snapshot snapshot = metrics.snapshot();
            generatedAtMs = Math.max(generatedAtMs, snapshot.generatedAtMs());
            environments.add(new EnvironmentMetrics(env.id(), snapshot));
        }
        if (generatedAtMs == 0L) {
            generatedAtMs = System.currentTimeMillis();
        }
        return new InternalMetricsView(generatedAtMs, List.copyOf(environments));
    }

    /**
     * 登录侧一键回滚：关闭分流，让全部账号回到 default 组（等价配置 {@code login.canary.enabled=false}）。
     *
     * <p>只影响当前进程运行期；恢复按原分组分流需重启或重新配置。
     */
    @PostMapping("/internal/canary/rollback")
    public CanaryRollbackResult rollbackCanary(@RequestBody(required = false) CanaryRollbackRequest request) {
        List<Integer> disabledEnvs = new ArrayList<>();
        if (request != null && request.envId() != null) {
            LoginEnvironment env = registry.require(Integer.toString(request.envId()));
            disable(env, disabledEnvs);
        } else {
            for (LoginEnvironment env : registry.all()) {
                disable(env, disabledEnvs);
            }
        }
        LOG.warn("action=canary.rollback operator={} actor={} reason={} disabledEnvs={} outcome=ok",
                request == null ? "-" : safe(request.operator()),
                request == null ? "-" : safe(request.actor()),
                request == null ? "-" : safe(request.reason()),
                disabledEnvs);
        return new CanaryRollbackResult(true, List.copyOf(disabledEnvs), "已关闭登录侧灰度分流");
    }

    private static void disable(LoginEnvironment env, List<Integer> disabledEnvs) {
        LoginController controller = env.loginController();
        if (controller == null) {
            return;
        }
        CanaryRouter canary = controller.canary();
        if (canary != null) {
            canary.disable();
        }
        disabledEnvs.add(env.id());
    }

    private static String safe(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        // 审计行只记短原因，避免把任意长文本写进日志。
        String trimmed = value.trim().replace('\n', ' ').replace('\r', ' ');
        return trimmed.length() <= 80 ? trimmed : trimmed.substring(0, 80);
    }

    /** 回滚请求：{@code envId} 为空 = 全部环境。 */
    public record CanaryRollbackRequest(Integer envId, String operator, String actor, String reason) {
        public CanaryRollbackRequest {
            if (envId != null && envId <= 0) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "envId 必须是正整数");
            }
        }
    }

    /** 回滚结果。 */
    public record CanaryRollbackResult(boolean ok, List<Integer> disabledEnvs, String message) {
    }

    /** 一个环境的指标快照。 */
    public record EnvironmentMetrics(int envId, GroupMetrics.Snapshot snapshot) {
    }

    /** 内部指标汇总视图。 */
    public record InternalMetricsView(long generatedAtMs, List<EnvironmentMetrics> environments) {
    }
}
