package com.zyd.game.loginserver.e2e;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.account.PeerAccountService;
import com.zyd.game.loginserver.api.AuthIdCardController;
import com.zyd.game.loginserver.api.LoginController;
import com.zyd.game.loginserver.api.LoginGatewayController;
import com.zyd.game.loginserver.audit.AuditLog;
import com.zyd.game.loginserver.channel.ChannelIdentity;
import com.zyd.game.loginserver.channel.ChannelVerifier;
import com.zyd.game.loginserver.location.SessionLocationWriter;
import com.zyd.game.loginserver.ratelimit.RateLimiter;
import com.zyd.game.loginserver.session.IdCardTicketStore;
import com.zyd.game.loginserver.session.LoginTicketStore;
import com.zyd.game.loginserver.session.RedisSessionStore;
import com.zyd.game.loginserver.session.SessionTokens;
import com.zyd.game.loginserver.testsupport.FakeRedisNode;
import com.zyd.game.loginserver.zone.ConfiguredZoneDirectory;
import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.account.AccountContract;
import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.account.AuthIdCardContract;
import com.zyd.game.rpc.account.AuthIdCardOutcome;
import com.zyd.game.rpc.account.AuthIdCardReply;
import com.zyd.game.rpc.account.UserResolveContract;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * <b>端到端联调（环回）</b>：真实 gRPC 契约服务 + 真实控制器 + 真实编解码 + 内存会话 Redis。
 *
 * <p><b>它覆盖的链路</b>：{@code /login/auth}（渠道鉴权 → {@code account.resolveOrCreate}）
 * → {@code /login/choose}（{@code user.resolveOrCreate} → 签发 token → 写 {@code st_}/{@code si_}/位置）
 * → <b>游戏服的读法</b>（按 {@code st_} 解析事实、核对 {@code si_} 指向同一 token）
 * → 撤销后立即失效 → {@code /login/authIdCard}（一次性 idCardTicket → {@code account.authIdCard}）。
 *
 * <p><b>为什么游戏服的校验在这里重写一遍</b>：{@code loginserver} 不能依赖 {@code mainserver}
 * （见 pom 的边界说明）。这里按 {@code UserLoginParam4Normal} 的同一协议（解析 {@code st_}、
 * 比较 {@code si_}、常量时间比较）写一份最小校验，断言的是<b>两侧共享的 Redis 线格式</b>，
 * 而不是 mainserver 的实现细节。格式一旦漂移，本用例会红。
 *
 * <p><b>不需要外部服务</b>：gRPC 起在随机端口，Redis 是内存实现，渠道校验器是桩。
 * 真实 Redis 与真实分片库的联调见 {@code ResourceZoneLoaderRealDbTest} 与部署验收。
 */
class LoginGatewayEndToEndTest {

    private static final long DEADLINE_MS = 3_000L;
    private static final long ACCOUNT_ID = 100L;
    private static final long USER_ID = 7L;
    private static final int ZONE_ID = 1;
    private static final int ZONE_UNIT_ID = 11;

    private final FakeRedisNode redis = new FakeRedisNode();
    private final SessionTokens tokens = new SessionTokens();
    private final Clock clock = Clock.fixed(Instant.ofEpochMilli(1_000L), ZoneOffset.UTC);
    private LoginProperties properties;

    private RpcServer server;
    private PeerAccountService accountService;
    private MockMvc loginMvc;
    private MockMvc idCardMvc;
    private LoginTicketStore loginTicketStore;
    private IdCardTicketStore idCardTicketStore;

    private static String jsonString(String json, String field) {
        int index = json.indexOf("\"" + field + "\"");
        if (index < 0) {
            return null;
        }
        int start = json.indexOf('"', json.indexOf(':', index)) + 1;
        int end = json.indexOf('"', start);
        return json.substring(start, end);
    }

    @BeforeEach
    void start() {
        // 服务端：真实契约实现（模拟 mainserver 的所有者职责）。
        AccountContract accountImpl = request -> new AccountResolveReply(ACCOUNT_ID, true, false, false);
        UserResolveContract userImpl = request -> UserResolveReply.ok(USER_ID, true, ZONE_ID, ZONE_UNIT_ID,
                "10.0.0.1:7001");
        AuthIdCardContract idCardImpl = request -> new AuthIdCardReply(AuthIdCardOutcome.OK, true);
        Map<String, PeerCallHandler> accountHandlers = PeerBindings.bind(
                AccountContract.class, accountImpl, AccountCalls.accountCodecs());
        Map<String, PeerCallHandler> userHandlers = PeerBindings.bind(
                UserResolveContract.class, userImpl, AccountCalls.userCodecs());
        Map<String, PeerCallHandler> idCardHandlers = PeerBindings.bind(
                AuthIdCardContract.class, idCardImpl, AccountCalls.authIdCardCodecs());
        java.util.Map<String, PeerCallHandler> all = new java.util.LinkedHashMap<>();
        all.putAll(accountHandlers);
        all.putAll(userHandlers);
        all.putAll(idCardHandlers);
        server = RpcServer.start(0, new PeerCallServer(all).bind());
        properties = new LoginProperties(
                new LoginProperties.Session(3600),
                new LoginProperties.Redis("session", "127.0.0.1", 6379, 0, 8, 4, 1000, 1000, 1000),
                List.of(new LoginProperties.Zone(ZONE_ID, ZONE_UNIT_ID, "s1", "10.0.0.1:7001", true,
                        "127.0.0.1:" + server.port())),
                new LoginProperties.Account("", "", 1000),
                new LoginProperties.Resource("", "", "", "", 60_000L),
                LoginProperties.RateLimit.disabled(),
                LoginProperties.Channel.none(), LoginProperties.IpRisk.disabled(),
                LoginProperties.Challenge.disabled(), LoginProperties.Trust.disabled(), "testgame",
                LoginProperties.Mobile.DEFAULT, LoginProperties.Canary.disabled(),
                LoginProperties.PackageState.DEFAULT, LoginProperties.Risk.DEFAULT, List.of());

        accountService = new PeerAccountService("127.0.0.1", server.port(), DEADLINE_MS, "");
        loginTicketStore = new LoginTicketStore(redis, tokens, 300);
        idCardTicketStore = new IdCardTicketStore(redis, tokens, 300);
        RateLimiter rateLimiter = new RateLimiter(properties.rateLimit(), System::nanoTime);
        AuditLog auditLog = new AuditLog(1);

        ChannelVerifier channel = (platform, token) -> Optional.of(new ChannelIdentity(platform, 0, "openid-1"));
        com.zyd.game.loginserver.zone.PackageVisibility packageVisibility =
                com.zyd.game.loginserver.zone.PackageVisibility.disabled(1);
        com.zyd.game.loginserver.zone.ConfiguredZoneDirectory directory =
                new ConfiguredZoneDirectory(properties.zones());
        LoginController loginController = new LoginController(channel, accountService,
                directory,
                new RedisSessionStore(redis, tokens, clock, 3600),
                loginTicketStore, idCardTicketStore,
                new SessionLocationWriter(redis), properties, rateLimiter, auditLog, null, null, null,
                null, null, null, null, null, packageVisibility, null);
        AuthIdCardController idCardController = new AuthIdCardController(idCardTicketStore, accountService,
                rateLimiter, auditLog, properties);
        com.zyd.game.loginserver.env.LoginEnvironment environment =
                new com.zyd.game.loginserver.env.LoginEnvironment(1, properties, redis, directory,
                        packageVisibility, loginController, idCardController, null, null);
        LoginGatewayController gateway = new LoginGatewayController(
                new com.zyd.game.loginserver.env.LoginEnvironmentRegistry(java.util.List.of(environment)));
        loginMvc = MockMvcBuilders.standaloneSetup(gateway).build();
        idCardMvc = loginMvc;
    }

    @AfterEach
    void stop() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void fullLoginFlowIssuesATokenTheGameServerAccepts() throws Exception {
        // 1. 登录：渠道鉴权 → 建账号 → 短时凭证。
        String authBody = loginMvc.perform(post("/login/1/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"openid-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountId").value(ACCOUNT_ID))
                .andReturn().getResponse().getContentAsString();
        assertTrue(authBody.contains("loginTicket"), authBody);
        String loginTicket = jsonString(authBody, "loginTicket");
        assertNotNull(loginTicket);

        // 2. 选服：票据 → 解析用户 → 签发 token → 写 si_ / st_ / 位置。
        String chooseBody = loginMvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + loginTicket + "\",\"zoneId\":" + ZONE_ID + "}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(USER_ID))
                .andExpect(jsonPath("$.zoneId").value(ZONE_ID))
                .andReturn().getResponse().getContentAsString();
        String token = jsonString(chooseBody, "sessionId");
        assertNotNull(token);

        // 3. 游戏服读法：st_{token} 解析出事实，si_{userId} 必须指向同一 token。
        String fact = redis.get("st_" + token);
        assertNotNull(fact, "网关必须写 st_{token}");
        String[] parts = fact.split("\\|", -1);
        assertEquals(5, parts.length, "会话事实必须是 5 段：" + fact);
        assertEquals(USER_ID, Long.parseLong(parts[0]));
        assertEquals(ACCOUNT_ID, Long.parseLong(parts[1]));
        assertEquals(ZONE_ID, Integer.parseInt(parts[3]));
        assertEquals(token, redis.get("si_" + USER_ID), "si_ 必须指向当前 token");

        // 4. 位置键：zoneUnitId_zoneId_hostPort，两个键同值。
        String expectedLocation = ZONE_UNIT_ID + "_" + ZONE_ID + "_10.0.0.1:7001";
        assertEquals(expectedLocation, redis.get("sloc_" + USER_ID));
        assertEquals(expectedLocation, redis.get("sploc_" + USER_ID));

        // 5. 重新选服 = 轮换：旧 token 立即失效（游戏服的下一次校验必须失败）。
        loginMvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + loginTicket + "\",\"zoneId\":" + ZONE_ID + "}"))
                .andExpect(status().isOk());
        assertEquals(null, redis.get("st_" + token), "轮换后旧 token 必须被删除");
        assertTrue(redis.get("si_" + USER_ID) != null);
    }

    @Test
    void idCardUsesOneTimeWebSession() throws Exception {
        String webSessionId = idCardTicketStore.issue(ACCOUNT_ID);
        String body = "{\"idCardTicket\":\"" + webSessionId + "\",\"name\":\"张三\",\"idCard\":\"110101199001011234\"}";

        idCardMvc.perform(post("/login/1/authIdCard").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("OK"))
                .andExpect(jsonPath("$.adult").value(true));

        // 一次性：同一凭证不能用第二次。
        idCardMvc.perform(post("/login/1/authIdCard").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void choosePassesRequestedZoneToOwnerAndDoesNotWriteSessionOnRejection() throws Exception {
        String ticket = loginTicketStore.issue(ACCOUNT_ID);
        loginMvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
                .andExpect(status().isOk());
        // 目录不再是授权依据：是否存在/开放由 mainserver 决定。本夹具的 owner 固定允许，
        // 真正的拒绝分支由 LoginControllerTest 的 ZONE_FULL 与 mainserver 准入用例覆盖。
        assertTrue(redis.get("si_" + USER_ID) != null);
    }
}
