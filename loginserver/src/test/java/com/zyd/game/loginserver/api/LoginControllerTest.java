package com.zyd.game.loginserver.api;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.account.AccountService;
import com.zyd.game.loginserver.audit.AuditLog;
import com.zyd.game.loginserver.channel.PassthroughChannelVerifier;
import com.zyd.game.loginserver.location.SessionLocationWriter;
import com.zyd.game.loginserver.session.RedisSessionStore;
import com.zyd.game.loginserver.session.SessionTokens;
import com.zyd.game.loginserver.session.WebSessionStore;
import com.zyd.game.loginserver.testsupport.FakeRedisNode;
import com.zyd.game.loginserver.zone.ConfiguredZoneDirectory;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 登录链路的 HTTP 语义：鉴权失败拒绝、选服未开放拒绝、成功时写出会话与位置。
 *
 * <p>用 standalone MockMvc 而不是 {@code @SpringBootTest}：本模块的装配需要真实 Redis，
 * 而这些断言只关心控制器与端口协作者的契约。装配本身的正确性由部署探针与
 * {@code SessionConfig} 的启动期校验负责。
 */
class LoginControllerTest {

    private final FakeRedisNode redis = new FakeRedisNode();
    private final SessionTokens tokens = new SessionTokens();
    private final Clock clock = Clock.fixed(Instant.ofEpochMilli(1_000L), ZoneOffset.UTC);
    private final LoginProperties properties = new LoginProperties(
            new LoginProperties.Session(3600),
            new LoginProperties.Redis("session", "127.0.0.1", 6379, 8, 4, 1000, 1000, 1000),
            List.of(new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true),
                    new LoginProperties.Zone(2, 22, "s2", "10.0.0.2:7002", false)),
            new LoginProperties.Account("", "", 1000),
            new LoginProperties.Resource("", "", "", "", 60_000L),
            LoginProperties.RateLimit.disabled(),
            LoginProperties.Channel.none());

    private final AccountService accountService = new AccountService() {
        @Override
        public long resolveOrCreateAccount(String platform, int channelId, String thirdAccount) {
            return 100;
        }

        @Override
        public long resolveOrCreateUser(long accountId, int zoneId) {
            return 7;
        }
    };

    private MockMvc mvc() {
        LoginController controller = new LoginController(new PassthroughChannelVerifier(), accountService,
                new ConfiguredZoneDirectory(properties.zones()),
                new RedisSessionStore(redis, tokens, clock, 3600),
                new WebSessionStore(redis, tokens, 300),
                new SessionLocationWriter(redis), properties,
                rateLimiter(), new AuditLog());
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    private com.zyd.game.loginserver.ratelimit.RateLimiter rateLimiter() {
        return new com.zyd.game.loginserver.ratelimit.RateLimiter(properties.rateLimit(), System::nanoTime);
    }

    @Test
    void enabledRateLimitRejectsAfterBurst() throws Exception {
        LoginProperties limited = new LoginProperties(properties.session(), properties.redis(),
                properties.zones(), properties.account(), properties.resource(),
                new LoginProperties.RateLimit(true, 1, 100, false), properties.channel());
        LoginController controller = new LoginController(new PassthroughChannelVerifier(), accountService,
                new ConfiguredZoneDirectory(properties.zones()),
                new RedisSessionStore(redis, tokens, clock, 3600),
                new WebSessionStore(redis, tokens, 300),
                new SessionLocationWriter(redis), limited,
                new com.zyd.game.loginserver.ratelimit.RateLimiter(limited.rateLimit(), System::nanoTime),
                new AuditLog());
        MockMvc mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(post("/login/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"openid-1\"}"))
                .andExpect(status().isOk());
        mvc.perform(post("/login/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"openid-1\"}"))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void loginIssuesWebSession() throws Exception {
        mvc().perform(post("/login/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"openid-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountId").value(100));
    }

    @Test
    void loginRejectsBlankToken() throws Exception {
        mvc().perform(post("/login/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void chooseSignsSessionAndWritesLocation() throws Exception {
        mvc().perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountId\":100,\"zoneId\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(7))
                .andExpect(jsonPath("$.zoneId").value(1));

        if (redis.get("si_7") == null) {
            throw new AssertionError("必须写入游戏服认的会话键 si_7");
        }
        if (!"11_1_10.0.0.1:7001".equals(redis.get("sloc_7"))) {
            throw new AssertionError("位置值必须是 zoneUnitId_zoneId_hostPort，实际 " + redis.get("sloc_7"));
        }
    }

    @Test
    void chooseRejectsClosedZone() throws Exception {
        mvc().perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountId\":100,\"zoneId\":2}"))
                .andExpect(status().isConflict());
    }

    @Test
    void chooseRejectsUnknownZone() throws Exception {
        mvc().perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountId\":100,\"zoneId\":99}"))
                .andExpect(status().isConflict());
    }

    @Test
    void chooseReportsUnavailableAccountContract() throws Exception {
        AccountService unavailable = new AccountService() {
            @Override
            public long resolveOrCreateAccount(String platform, int channelId, String thirdAccount) {
                throw new IllegalStateException("no contract");
            }

            @Override
            public long resolveOrCreateUser(long accountId, int zoneId) {
                throw new IllegalStateException("no contract");
            }
        };
        LoginController controller = new LoginController(new PassthroughChannelVerifier(), unavailable,
                new ConfiguredZoneDirectory(properties.zones()),
                new RedisSessionStore(redis, tokens, clock, 3600),
                new WebSessionStore(redis, tokens, 300),
                new SessionLocationWriter(redis), properties,
                rateLimiter(), new AuditLog());

        MockMvcBuilders.standaloneSetup(controller).build()
                .perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"accountId\":100,\"zoneId\":1}"))
                .andExpect(status().isServiceUnavailable());
    }
}
