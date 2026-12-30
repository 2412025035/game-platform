package com.zyd.game.loginserver.env;

import com.sun.net.httpserver.HttpServer;
import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.api.ApiExceptionHandler;
import com.zyd.game.loginserver.api.LoginGatewayController;
import com.zyd.game.loginserver.config.JacksonConfig;
import com.zyd.game.loginserver.testsupport.FakeRedisNode;
import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.account.AccountContract;
import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 多环境路由与隔离：{@code /login/{envId}/*}、非法/未配置 envId、环境配置继承与覆盖、
 * 会话 Redis 按环境独立以及同逻辑库冲突拒绝启动。
 */
class LoginEnvironmentRoutingTest {

    private final Map<Integer, FakeRedisNode> redisByEnv = new ConcurrentHashMap<>();
    private HttpServer channelStub;
    private RpcServer rpcServer;
    private MockMvc mvc;

    private static LoginProperties.Environment envOne() {
        return LoginProperties.Environment.inherit(1);
    }

    private static LoginProperties.Environment envTwo() {
        return new LoginProperties.Environment(2, null,
                new LoginProperties.Redis("session", "127.0.0.1", 6379, 1, 8, 4, 1000, 1000, 1000),
                java.util.List.of(new LoginProperties.Zone(2, 22, "s2", "10.0.0.2:7002", true, "10.0.0.2:7002")),
                null, null, null, null, null, null, null, null, null, null);
    }

    private static LoginProperties config(String channelUrl, int rpcPort) {
        return new LoginProperties(
                new LoginProperties.Session(3600),
                new LoginProperties.Redis("session", "127.0.0.1", 6379, 0, 8, 4, 1000, 1000, 1000),
                java.util.List.of(new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true, "10.0.0.1:7001")),
                new LoginProperties.Account("127.0.0.1:" + rpcPort, "", 2000),
                new LoginProperties.Resource("", "", "", "", 60_000L),
                LoginProperties.RateLimit.disabled(),
                new LoginProperties.Channel(Map.of("sdk",
                        new LoginProperties.Endpoint(channelUrl, 1000, 2000, "channelID", "thirdAccount"))),
                LoginProperties.IpRisk.disabled(), LoginProperties.Challenge.disabled(),
                LoginProperties.Trust.disabled(), "testgame", LoginProperties.Mobile.DEFAULT,
                LoginProperties.Canary.disabled(), LoginProperties.PackageState.DEFAULT,
                LoginProperties.Risk.DEFAULT,
                java.util.List.of(envOne(), envTwo()));
    }

    @BeforeEach
    void start() throws Exception {
        channelStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        channelStub.createContext("/verify", exchange -> {
            byte[] response = "{\"code\":1,\"data\":{\"channelID\":0,\"thirdAccount\":\"openid-1\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        channelStub.start();
        String channelUrl = "http://127.0.0.1:" + channelStub.getAddress().getPort() + "/verify";

        Map<String, PeerCallHandler> handlers = PeerBindings.bind(AccountContract.class,
                request -> new AccountResolveReply(100L, false, false, false), AccountCalls.accountCodecs());
        rpcServer = RpcServer.start(0, new PeerCallServer(handlers).bind());

        LoginProperties root = config(channelUrl, rpcServer.port());
        SessionRedisFactory redisFactory = (envId, redis) -> {
            FakeRedisNode node = new FakeRedisNode();
            redisByEnv.put(envId, node);
            return node;
        };
        LoginEnvironmentFactory factory = new LoginEnvironmentFactory(redisFactory, Clock.systemUTC());
        LoginEnvironmentRegistry registry = new LoginEnvironmentRegistry(
                java.util.List.of(factory.create(envOne(), root), factory.create(envTwo(), root)));
        LoginGatewayController gateway = new LoginGatewayController(registry);

        tools.jackson.databind.json.JsonMapper.Builder jsonBuilder =
                tools.jackson.databind.json.JsonMapper.builder();
        new JacksonConfig().strictLoginJson().customize(jsonBuilder);
        mvc = MockMvcBuilders.standaloneSetup(gateway)
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new JacksonJsonHttpMessageConverter(jsonBuilder.build()))
                .build();
    }

    @AfterEach
    void stop() {
        if (channelStub != null) {
            channelStub.stop(0);
        }
        if (rpcServer != null) {
            rpcServer.close();
        }
    }

    @Test
    void routesOnlyUnderEnvPathAndValidatesEnvId() throws Exception {
        mvc.perform(post("/login/1/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"ok\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/login/abc/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"ok\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.reason").value("INVALID_ENV_ID"));
        mvc.perform(post("/login/0/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"ok\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/login/99/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"ok\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.reason").value("ENV_NOT_FOUND"));
    }

    @Test
    void environmentsAreIsolatedAndConfigIsInheritedOrOverridden() throws Exception {
        // 环境 1 继承共享配置：可见 zone 1。
        String ticket1 = authAndGetTicket("/login/1/auth");
        mvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket1 + "\",\"packageId\":\"1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(1))
                .andExpect(jsonPath("$.zones[0].zoneId").value(1));

        // 环境 2 覆盖了 zones：可见 zone 2；环境 1 的票据在环境 2 的 Redis 中无效。
        mvc.perform(post("/login/2/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket1 + "\",\"packageId\":\"1\"}"))
                .andExpect(status().isUnauthorized());
        String ticket2 = authAndGetTicket("/login/2/auth");
        mvc.perform(post("/login/2/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket2 + "\",\"packageId\":\"1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(1))
                .andExpect(jsonPath("$.zones[0].zoneId").value(2));
        mvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket2 + "\",\"packageId\":\"1\"}"))
                .andExpect(status().isUnauthorized());
        org.junit.jupiter.api.Assertions.assertNotSame(redisByEnv.get(1), redisByEnv.get(2));
    }

    @Test
    void duplicateSessionRedisTargetRejectedAtStartup() {
        LoginProperties props = config("http://127.0.0.1:1/verify", 16210);
        LoginProperties effective = props.effectiveFor(LoginProperties.Environment.inherit(1));
        LoginEnvironment first = new LoginEnvironment(1, effective, null, null, null, null, null, null, null);
        LoginEnvironment second = new LoginEnvironment(2, effective, null, null, null, null, null, null, null);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new LoginEnvironmentRegistry(java.util.List.of(first, second)));
        org.junit.jupiter.api.Assertions.assertTrue(error.getMessage().contains("Redis"), error.getMessage());
    }

    private String authAndGetTicket(String path) throws Exception {
        String body = mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"ok\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        int idx = body.indexOf("\"loginTicket\":\"");
        int start = idx + "\"loginTicket\":\"".length();
        int end = body.indexOf('"', start);
        return body.substring(start, end);
    }
}
