package com.zyd.game.loginserver.api;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import com.zyd.game.loginserver.audit.GroupMetrics;
import com.zyd.game.loginserver.env.LoginEnvironment;
import com.zyd.game.loginserver.env.LoginEnvironmentRegistry;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 客户端热更指标上报入口（S1 §3.2）。
 *
 * <h2>载荷契约（无 PII）</h2>
 * <pre>
 * POST /h5/metrics/client?envId=1
 * Authorization: Bearer &lt;loginTicket&gt;
 * {
 *   "canaryGroup": "canary-a",
 *   "assetGroup": "canary-a",
 *   "shellBuildId": "b-...",
 *   "appBuildIds": {"doudizhu": "b-..."},
 *   "counters": {"h5_update_failures": 1, ...},
 *   "scenario": "healthy"
 * }
 * </pre>
 *
 * <p><b>只传组名、buildId 与计数器</b>：账号 id / token / 设备 id 不进载荷；登录票据只放在
 * {@code Authorization} 头里用于鉴权，不落指标也不写审计。未知字段由全局严格 JSON 配置拒绝。
 *
 * <p><b>限流复用登录链路</b>：{@link ClientAddress} + 环境的 {@code RateLimiter}，超限 429；
 * 票据无效 401；字段不合白名单 400；成功返回 202。
 */
@RestController
public class ClientMetricsController {

    private static final Pattern GROUP = Pattern.compile("[A-Za-z0-9_.-]{1,32}");
    private static final Pattern BUILD_ID = Pattern.compile("[A-Za-z0-9_.-]{0,64}");
    private static final Pattern SCENARIO = Pattern.compile("[A-Za-z0-9_.:-]{1,32}");

    private static final int MAX_COUNTERS = 16;
    private static final int MAX_APPS = 8;
    private static final long MAX_COUNTER_VALUE = 1_000_000L;

    private final LoginEnvironmentRegistry registry;

    public ClientMetricsController(LoginEnvironmentRegistry registry) {
        this.registry = registry;
    }

    @PostMapping("/h5/metrics/client")
    public ResponseEntity<Map<String, Object>> report(
            @RequestParam(name = "envId", required = false) String envIdParam,
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @RequestBody(required = false) ClientMetricsRequest request,
            HttpServletRequest http) {
        LoginEnvironment env = resolveEnvironment(envIdParam);
        LoginController controller = env.loginController();
        if (controller == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "登录环境未就绪");
        }
        String client = ClientAddress.resolve(http, env.properties().rateLimit().trustForwardedFor());
        // 复用登录限流器：同一地址的登录与上报共用额度，避免上报通道成为绕过限流的缺口。
        controller.rateLimiter().check(client);
        String ticket = bearerToken(authorization);
        if (ticket == null || ticket.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "缺少登录票据");
        }
        Optional<Long> accountId;
        try {
            accountId = controller.loginTicketStore().find(ticket);
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "票据存储暂不可用");
        }
        if (accountId.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "loginTicket 无效或已过期");
        }
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体必填");
        }
        ValidatedPayload payload = validate(request);
        GroupMetrics metrics = controller.groupMetrics();
        metrics.recordClientReport(payload.canaryGroup(), payload.assetGroup(), payload.shellBuildId(),
                payload.counters(), payload.appBuildIds(), payload.scenario());
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("accepted", true));
    }

    private LoginEnvironment resolveEnvironment(String rawEnvId) {
        if (rawEnvId == null || rawEnvId.isBlank()) {
            return registry.find(1).orElseGet(() -> registry.all().get(0));
        }
        return registry.require(rawEnvId);
    }

    private static String bearerToken(String header) {
        if (header == null) {
            return null;
        }
        String trimmed = header.trim();
        if (trimmed.length() > 7 && trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return trimmed.substring(7).trim();
        }
        return null;
    }

    private static ValidatedPayload validate(ClientMetricsRequest request) {
        String canaryGroup = normalizeGroup(request.canaryGroup(), "canaryGroup");
        String assetGroup = normalizeGroup(request.assetGroup(), "assetGroup");
        String shellBuildId = request.shellBuildId() == null ? "" : request.shellBuildId().trim();
        if (!BUILD_ID.matcher(shellBuildId).matches()) {
            throw badRequest("shellBuildId 只允许 [A-Za-z0-9_.-]，最长 64");
        }
        Map<String, String> appBuildIds = new LinkedHashMap<>();
        if (request.appBuildIds() != null) {
            if (request.appBuildIds().size() > MAX_APPS) {
                throw badRequest("appBuildIds 最多 " + MAX_APPS + " 项");
            }
            for (Map.Entry<String, String> entry : request.appBuildIds().entrySet()) {
                String appId = entry.getKey();
                String buildId = entry.getValue();
                if (appId == null || !GROUP.matcher(appId).matches()) {
                    throw badRequest("appBuildIds 的 appId 只允许 [A-Za-z0-9_.-]{1,32}");
                }
                if (buildId == null || !BUILD_ID.matcher(buildId.trim()).matches()) {
                    throw badRequest("appBuildIds 的 buildId 只允许 [A-Za-z0-9_.-]，最长 64");
                }
                appBuildIds.put(appId, buildId.trim());
            }
        }
        Map<String, Long> counters = new LinkedHashMap<>();
        if (request.counters() != null) {
            if (request.counters().size() > MAX_COUNTERS) {
                throw badRequest("counters 最多 " + MAX_COUNTERS + " 项");
            }
            for (Map.Entry<String, Long> entry : request.counters().entrySet()) {
                String name = entry.getKey();
                Long value = entry.getValue();
                if (name == null || !GroupMetrics.ALLOWED_CLIENT_COUNTERS.contains(name)) {
                    throw badRequest("counters 含未登记的指标名");
                }
                if (value == null || value < 0L || value > MAX_COUNTER_VALUE) {
                    throw badRequest("counters 的值必须是 0.." + MAX_COUNTER_VALUE + " 的整数");
                }
                counters.put(name, value);
            }
        }
        String scenario;
        if (request.scenario() == null || request.scenario().isBlank()) {
            scenario = "unknown";
        } else {
            scenario = request.scenario().trim();
            if (!SCENARIO.matcher(scenario).matches()) {
                throw badRequest("scenario 只允许 [A-Za-z0-9_.:-]，最长 32");
            }
        }
        return new ValidatedPayload(canaryGroup, assetGroup, shellBuildId, Map.copyOf(appBuildIds),
                Map.copyOf(counters), scenario);
    }

    private static String normalizeGroup(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return GroupMetrics.DEFAULT_GROUP;
        }
        String trimmed = raw.trim();
        if (!GROUP.matcher(trimmed).matches()) {
            throw badRequest(field + " 只允许 [A-Za-z0-9_.-]{1,32}");
        }
        return trimmed;
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    /**
     * 客户端上报载荷。
     *
     * <p>字段集合即白名单：多一个字段都会被全局严格 JSON 配置拒绝（例如 accountId / token / deviceId）。
     */
    public record ClientMetricsRequest(String canaryGroup, String assetGroup, String shellBuildId,
                                       Map<String, String> appBuildIds, Map<String, Long> counters,
                                       String scenario) {
    }

    private record ValidatedPayload(String canaryGroup, String assetGroup, String shellBuildId,
                                    Map<String, String> appBuildIds, Map<String, Long> counters,
                                    String scenario) {
    }
}
