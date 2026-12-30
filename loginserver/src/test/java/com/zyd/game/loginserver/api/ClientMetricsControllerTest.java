package com.zyd.game.loginserver.api;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.audit.AuditLog;
import com.zyd.game.loginserver.audit.GroupMetrics;
import com.zyd.game.loginserver.config.JacksonConfig;
import com.zyd.game.loginserver.env.LoginEnvironment;
import com.zyd.game.loginserver.env.LoginEnvironmentRegistry;
import com.zyd.game.loginserver.ratelimit.RateLimiter;
import com.zyd.game.loginserver.session.LoginTicketStore;
import com.zyd.game.loginserver.session.SessionTokens;
import com.zyd.game.loginserver.testsupport.FakeRedisNode;
import com.zyd.game.loginserver.zone.CanaryRouter;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ClientMetricsControllerTest {

    private final FakeRedisNode redis = new FakeRedisNode();
    private final SessionTokens tokens = new SessionTokens();
    private final LoginTicketStore loginTickets = new LoginTicketStore(redis, tokens, 300);
    private final GroupMetrics metrics = new GroupMetrics(Clock.fixed(Instant.ofEpochMilli(50_000L), ZoneOffset.UTC),
            60_000L, 5);

    private LoginProperties config(LoginProperties.RateLimit rateLimit) {
        return new LoginProperties(
                new LoginProperties.Session(3600),
                new LoginProperties.Redis("session", "127.0.0.1", 6379, 0, 8, 4, 1000, 1000, 1000),
                List.of(new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true, "10.0.0.1:7001")),
                new LoginProperties.Account("", "", 1000), new LoginProperties.Resource("", "", "", "", 60_000L),
                rateLimit, LoginProperties.Channel.none(), LoginProperties.IpRisk.disabled(),
                LoginProperties.Challenge.disabled(), LoginProperties.Trust.disabled(), "testgame",
                LoginProperties.Mobile.DEFAULT, LoginProperties.Canary.disabled(),
                LoginProperties.PackageState.DEFAULT, LoginProperties.Risk.DEFAULT, List.of());
    }

    private MockMvc mvc(LoginProperties config, CanaryRouter canary, LoginTicketStore tickets,
                        GroupMetrics groupMetrics, FakeRedisNode redisNode) {
        LoginController controller = new LoginController(null, null, null, null, tickets, null, null, config,
                new RateLimiter(config.rateLimit(), System::nanoTime), new AuditLog(1),
                null, null, null, null, null, null, null, canary, null, groupMetrics);
        LoginEnvironment environment = new LoginEnvironment(1, config, redisNode, null, null, controller,
                null, groupMetrics, null);
        LoginEnvironmentRegistry registry = new LoginEnvironmentRegistry(List.of(environment));
        JsonMapper.Builder builder = JsonMapper.builder();
        new JacksonConfig().strictLoginJson().customize(builder);
        return MockMvcBuilders.standaloneSetup(new ClientMetricsController(registry),
                        new InternalCanaryController(registry))
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new org.springframework.http.converter.json.JacksonJsonHttpMessageConverter(
                        builder.build()))
                .build();
    }

    private MockMvc mvc() {
        return mvc(config(LoginProperties.RateLimit.disabled()), null, loginTickets, metrics, redis);
    }

    private String ticket() {
        return loginTickets.issue(100L);
    }

    private static String validPayload(String canaryGroup) {
        return "{\"canaryGroup\":\"" + canaryGroup + "\",\"assetGroup\":\"canary-a\","
                + "\"shellBuildId\":\"b-shell-1\",\"appBuildIds\":{\"doudizhu\":\"b-ddz-1\"},"
                + "\"counters\":{\"h5_update_failures\":2,\"h5_update_rollbacks\":1},\"scenario\":\"healthy\"}";
    }

    @Test
    void acceptsValidReportAndAggregatesByGroup() throws Exception {
        String ticket = ticket();
        MockMvc mvc = mvc();
        mvc.perform(post("/h5/metrics/client").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + ticket)
                        .content(validPayload("canary-a")))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.accepted").value(true));
        mvc.perform(post("/h5/metrics/client").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + ticket)
                        .content(validPayload("canary-a")))
                .andExpect(status().isAccepted());

        GroupMetrics.Snapshot snapshot = metrics.snapshot();
        assertEquals(1, snapshot.clientMetrics().size());
        GroupMetrics.ClientGroupMetrics row = snapshot.clientMetrics().get(0);
        assertEquals("canary-a", row.canaryGroup());
        assertEquals("canary-a", row.assetGroup());
        assertEquals("b-shell-1", row.shellBuildId());
        assertEquals(2L, row.reports());
        assertEquals(4L, row.counters().get("h5_update_failures"));
        assertEquals(2L, row.counters().get("h5_update_rollbacks"));
        assertEquals(2L, row.scenarios().get("healthy"));
        assertEquals("b-ddz-1", row.appBuildIds().get("doudizhu"));
        // 票据/账号不落指标
        String rendered = snapshot.toString();
        assertFalse(rendered.contains(ticket), "指标快照不能包含登录票据");
        assertFalse(rendered.contains("100"), "指标快照不能包含账号 id");

        // 内部只读接口能看到同一份汇总
        mvc.perform(get("/internal/metrics/groups"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.environments[0].envId").value(1))
                .andExpect(jsonPath("$.environments[0].snapshot.clientMetrics[0].reports").value(2));
    }

    @Test
    void rejectsMissingOrInvalidTicket() throws Exception {
        MockMvc mvc = mvc();
        mvc.perform(post("/h5/metrics/client").contentType(MediaType.APPLICATION_JSON)
                        .content(validPayload("default")))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/h5/metrics/client").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer not-a-ticket")
                        .content(validPayload("default")))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/h5/metrics/client").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Basic abc")
                        .content(validPayload("default")))
                .andExpect(status().isUnauthorized());
        assertTrue(metrics.snapshot().clientMetrics().isEmpty());
    }

    @Test
    void rejectsInvalidFieldsAndUnknownFields() throws Exception {
        MockMvc mvc = mvc();
        String ticket = ticket();
        List<String> badBodies = List.of(
                // 组名白名单
                validPayload("../etc"),
                // shellBuildId 非法字符
                validPayload("default").replace("b-shell-1", "b-shell/1"),
                // 未登记计数器
                validPayload("default").replace("h5_update_failures", "evil_counter"),
                // 负数计数器
                validPayload("default").replace("\"h5_update_failures\":2", "\"h5_update_failures\":-1"),
                // 场景白名单
                validPayload("default").replace("healthy", "bad scenario"),
                // 未知字段（PII 字段必须被严格 JSON 拒绝）
                validPayload("default").replace("{\"canaryGroup\"", "{\"accountId\":100,\"canaryGroup\""));
        for (String body : badBodies) {
            mvc.perform(post("/h5/metrics/client").contentType(MediaType.APPLICATION_JSON)
                            .header("Authorization", "Bearer " + ticket)
                            .content(body))
                    .andExpect(status().isBadRequest());
        }
        // 超过 appBuildIds 上限
        StringBuilder many = new StringBuilder("{\"appBuildIds\":{");
        for (int i = 0; i < 9; i++) {
            if (i > 0) {
                many.append(',');
            }
            many.append("\"app").append(i).append("\":\"b").append(i).append('"');
        }
        many.append("},\"scenario\":\"healthy\"}");
        mvc.perform(post("/h5/metrics/client").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + ticket)
                        .content(many.toString()))
                .andExpect(status().isBadRequest());
        assertTrue(metrics.snapshot().clientMetrics().isEmpty());
    }

    @Test
    void rateLimitsReportEndpoint() throws Exception {
        LoginProperties limited = config(new LoginProperties.RateLimit(true, 1, 100, false, 0, 0, 0));
        MockMvc mvc = mvc(limited, null, loginTickets, metrics, redis);
        String ticket = ticket();
        mvc.perform(post("/h5/metrics/client").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + ticket)
                        .content(validPayload("default")))
                .andExpect(status().isAccepted());
        mvc.perform(post("/h5/metrics/client").contentType(MediaType.APPLICATION_JSON)
                        .header("Authorization", "Bearer " + ticket)
                        .content(validPayload("default")))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void internalRollbackDisablesCanaryAtRuntime() throws Exception {
        LoginProperties.Canary canaryConfig = new LoginProperties.Canary(true, Map.of("canary-a", 100),
                Map.of(), "canary:", Map.of());
        LoginProperties props = new LoginProperties(config(LoginProperties.RateLimit.disabled()).session(),
                config(LoginProperties.RateLimit.disabled()).redis(), config(LoginProperties.RateLimit.disabled()).zones(),
                config(LoginProperties.RateLimit.disabled()).account(), config(LoginProperties.RateLimit.disabled()).resource(),
                LoginProperties.RateLimit.disabled(), LoginProperties.Channel.none(), LoginProperties.IpRisk.disabled(),
                LoginProperties.Challenge.disabled(), LoginProperties.Trust.disabled(), "testgame",
                LoginProperties.Mobile.DEFAULT, canaryConfig, LoginProperties.PackageState.DEFAULT,
                LoginProperties.Risk.DEFAULT, List.of());
        CanaryRouter router = new CanaryRouter(canaryConfig);
        assertEquals("canary-a", router.groupOf(42L, "1.0.0"));
        MockMvc mvc = mvc(props, router, loginTickets, metrics, redis);
        mvc.perform(post("/internal/canary/rollback").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"envId\":1,\"operator\":\"ops\",\"reason\":\"revert\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.ok").value(true))
                .andExpect(jsonPath("$.disabledEnvs[0]").value(1));
        assertTrue(router.runtimeDisabled());
        assertEquals("default", router.groupOf(42L, "1.0.0"));
    }
}
