package com.zyd.game.loginserver.api;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.account.AccountService;
import com.zyd.game.loginserver.audit.AuditLog;
import com.zyd.game.loginserver.audit.GroupMetrics;
import com.zyd.game.loginserver.channel.PassthroughChannelVerifier;
import com.zyd.game.loginserver.config.JacksonConfig;
import com.zyd.game.loginserver.location.SessionLocationWriter;
import com.zyd.game.loginserver.session.IdCardTicketStore;
import com.zyd.game.loginserver.session.LoginTicketStore;
import com.zyd.game.loginserver.session.RedisSessionStore;
import com.zyd.game.loginserver.session.SessionTokens;
import com.zyd.game.loginserver.testsupport.FakeRedisNode;
import com.zyd.game.loginserver.zone.ConfiguredZoneDirectory;
import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.account.UserResolveOutcome;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.account.UserResolveRequest;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class LoginControllerTest {

    private static final long ACCOUNT_ID = 100;
    private static final long USER_ID = 7;

    private final FlakyRedis redis = new FlakyRedis();
    private final SessionTokens tokens = new SessionTokens();
    private final Clock clock = Clock.fixed(Instant.ofEpochMilli(1_000L), ZoneOffset.UTC);
    private final LoginProperties properties = new LoginProperties(
            new LoginProperties.Session(3600),
            new LoginProperties.Redis("session", "127.0.0.1", 6379, 0, 8, 4, 1000, 1000, 1000),
            List.of(new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true, "10.0.0.1:7001"),
                    new LoginProperties.Zone(2, 22, "s2", "10.0.0.2:7002", false, "10.0.0.2:7002")),
            new LoginProperties.Account("", "", 1000), new LoginProperties.Resource("", "", "", "", 60_000L),
            LoginProperties.RateLimit.disabled(), LoginProperties.Channel.none(), LoginProperties.IpRisk.disabled(),
            LoginProperties.Challenge.disabled(), LoginProperties.Trust.disabled(), "testgame",
            LoginProperties.Mobile.DEFAULT, LoginProperties.Canary.disabled(), LoginProperties.PackageState.DEFAULT, LoginProperties.Risk.DEFAULT, List.of());

    private final AccountService accountService = new AccountService() {
        @Override
        public AccountResolveReply resolveOrCreateAccount(String platform, int channelId, String thirdAccount) {
            return new AccountResolveReply(ACCOUNT_ID, false, true, true);
        }

        @Override
        public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
            return UserResolveReply.ok(USER_ID, true, request.zoneId(), 11, "10.0.0.1:7001");
        }

        @Override
        public com.zyd.game.rpc.account.UserRolesReply listRoles(
                com.zyd.game.rpc.account.UserRolesRequest request) {
            return new com.zyd.game.rpc.account.UserRolesReply(java.util.List.of());
        }
    };

    private final LoginTicketStore loginTickets = new LoginTicketStore(redis, tokens, 300);
    private final IdCardTicketStore idCardTickets = new IdCardTicketStore(redis, tokens, 300);

    private static com.zyd.game.loginserver.zone.PackageVisibility visibility(
            java.util.List<java.util.List<String>> packageRows) {
        com.zyd.game.misc.config.ConfigRowSource source = sql -> {
            if (sql.contains("FROM commonconfig")) {
                return List.of(java.util.Arrays.asList("defaultPackageVersion", "1.0"));
            }
            if (sql.contains("FROM packagestateconfig")) {
                return packageRows;
            }
            throw new IllegalArgumentException("unexpected sql: " + sql);
        };
        com.zyd.game.misc.config.CommonConfigCache common =
                new com.zyd.game.misc.config.CommonConfigCache(source);
        com.zyd.game.misc.config.PackageStateConfigCache pkg =
                new com.zyd.game.misc.config.PackageStateConfigCache(source);
        common.reload();
        pkg.reload();
        return new com.zyd.game.loginserver.zone.PackageVisibility(1, common, pkg);
    }

    private static java.util.List<String> packageRow(String packageId, String allowed, String hidden,
                                                     String deny) {
        return java.util.Arrays.asList("1", packageId, "1.0", allowed, hidden, deny, "", "", "", "1");
    }

    private static String solve(String prefix, int difficultyBits) {
        for (int i = 0; i < 10_000_000; i++) {
            String nonce = Integer.toString(i);
            if (com.zyd.game.risk.ProofOfWork.verify(prefix, difficultyBits, nonce)) {
                return nonce;
            }
        }
        throw new AssertionError("在预算内没找到解");
    }

    private MockMvc mvc(AccountService accounts, LoginProperties config) {
        return mvc(accounts, config, new ConfiguredZoneDirectory(config.zones()));
    }

    private MockMvc mvc(AccountService accounts, LoginProperties config,
                        com.zyd.game.loginserver.zone.ZoneDirectory directory) {
        return mvc(accounts, config, directory, null);
    }

    private MockMvc mvc(AccountService accounts, LoginProperties config,
                        com.zyd.game.loginserver.zone.ZoneDirectory directory,
                        com.zyd.game.loginserver.challenge.ChallengeService challenge) {
        return mvc(accounts, config, directory, challenge, null);
    }

    private MockMvc mvc(AccountService accounts, LoginProperties config,
                        com.zyd.game.loginserver.zone.ZoneDirectory directory,
                        com.zyd.game.loginserver.challenge.ChallengeService challenge,
                        com.zyd.game.loginserver.ratelimit.RateLimitService shared) {
        return mvc(accounts, config, directory, challenge, shared, null);
    }

    private MockMvc mvc(AccountService accounts, LoginProperties config,
                        com.zyd.game.loginserver.zone.ZoneDirectory directory,
                        com.zyd.game.loginserver.challenge.ChallengeService challenge,
                        com.zyd.game.loginserver.ratelimit.RateLimitService shared,
                        com.zyd.game.loginserver.trust.TrustStateService trust) {
        return mvc(accounts, config, directory, challenge, shared, trust, null);
    }

    private MockMvc mvc() {
        return mvc(accountService, properties);
    }

    private String loginTicket() {
        return loginTickets.issue(ACCOUNT_ID);
    }

    private MockMvc mvc(AccountService accounts, LoginProperties config,
                        com.zyd.game.loginserver.zone.ZoneDirectory directory,
                        com.zyd.game.loginserver.challenge.ChallengeService challenge,
                        com.zyd.game.loginserver.ratelimit.RateLimitService shared,
                        com.zyd.game.loginserver.trust.TrustStateService trust,
                        com.zyd.game.loginserver.zone.CanaryRouter canary) {
        return mvc(accounts, config, directory, challenge, shared, trust, canary,
                com.zyd.game.loginserver.zone.PackageVisibility.disabled(1));
    }

    private MockMvc mvc(AccountService accounts, LoginProperties config,
                        com.zyd.game.loginserver.zone.ZoneDirectory directory,
                        com.zyd.game.loginserver.challenge.ChallengeService challenge,
                        com.zyd.game.loginserver.ratelimit.RateLimitService shared,
                        com.zyd.game.loginserver.trust.TrustStateService trust,
                        com.zyd.game.loginserver.zone.CanaryRouter canary,
                        com.zyd.game.loginserver.zone.PackageVisibility packageVisibility) {
        return mvc(accounts, config, directory, challenge, shared, trust, canary, packageVisibility,
                new GroupMetrics());
    }

    private MockMvc mvc(AccountService accounts, LoginProperties config,
                        com.zyd.game.loginserver.zone.ZoneDirectory directory,
                        com.zyd.game.loginserver.challenge.ChallengeService challenge,
                        com.zyd.game.loginserver.ratelimit.RateLimitService shared,
                        com.zyd.game.loginserver.trust.TrustStateService trust,
                        com.zyd.game.loginserver.zone.CanaryRouter canary,
                        com.zyd.game.loginserver.zone.PackageVisibility packageVisibility,
                        GroupMetrics groupMetrics) {
        LoginController controller = new LoginController(new PassthroughChannelVerifier(), accounts,
                directory, new RedisSessionStore(redis, tokens, clock, 3600),
                loginTickets, idCardTickets, new SessionLocationWriter(redis), config,
                new com.zyd.game.loginserver.ratelimit.RateLimiter(config.rateLimit(), System::nanoTime, shared),
                new AuditLog(1),
                new com.zyd.game.loginserver.device.DeviceProfileRecorder(
                        new com.zyd.game.loginserver.device.DeviceFingerprintService(),
                        new com.zyd.game.loginserver.device.RedisDeviceRegistry(redis)),
                null, challenge, trust, null, null, null, canary, packageVisibility, groupMetrics);
        com.zyd.game.loginserver.env.LoginEnvironment environment =
                new com.zyd.game.loginserver.env.LoginEnvironment(1, config, redis, directory,
                        packageVisibility, controller, null, null, null);
        LoginGatewayController gateway = new LoginGatewayController(
                new com.zyd.game.loginserver.env.LoginEnvironmentRegistry(List.of(environment)));
        tools.jackson.databind.json.JsonMapper.Builder jsonBuilder =
                tools.jackson.databind.json.JsonMapper.builder();
        new JacksonConfig().strictLoginJson().customize(jsonBuilder);
        tools.jackson.databind.json.JsonMapper mapper = jsonBuilder.build();
        return MockMvcBuilders.standaloneSetup(gateway)
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new org.springframework.http.converter.json.JacksonJsonHttpMessageConverter(mapper))
                .build();
    }

    @Test
    void enabledRateLimitRejectsAfterBurst() throws Exception {
        LoginProperties limited = new LoginProperties(properties.session(), properties.redis(),
                properties.zones(), properties.account(), properties.resource(),
                new LoginProperties.RateLimit(true, 1, 100, false, 0, 0, 0), properties.channel(), properties.ipRisk(),
                properties.challenge(), properties.trust(), properties.product(), properties.mobile(), LoginProperties.Canary.disabled(), LoginProperties.PackageState.DEFAULT, LoginProperties.Risk.DEFAULT, List.of());
        MockMvc mvc = mvc(accountService, limited);
        String body = "{\"platform\":\"sdk\",\"token\":\"openid-1\"}";
        mvc.perform(post("/login/1/auth").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        mvc.perform(post("/login/1/auth").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void challengeRequiredCanBeSolvedThenLoginSucceeds() throws Exception {
        LoginProperties challengeEnabled = new LoginProperties(properties.session(), properties.redis(),
                properties.zones(), properties.account(), properties.resource(),
                new LoginProperties.RateLimit(true, 100, 100, false, 60, 1, 100),
                properties.channel(), properties.ipRisk(),
                new LoginProperties.Challenge(true, 8, 300, 1800), properties.trust(), properties.product(), properties.mobile(), LoginProperties.Canary.disabled(), LoginProperties.PackageState.DEFAULT, LoginProperties.Risk.DEFAULT, List.of());
        com.zyd.game.loginserver.challenge.ChallengeService challengeService =
                new com.zyd.game.loginserver.challenge.ChallengeService(redis, tokens, 8, 300, 1800);
        com.zyd.game.loginserver.ratelimit.RateLimitService shared =
                new com.zyd.game.loginserver.ratelimit.RateLimitService(
                        new com.zyd.game.loginserver.ratelimit.RedisSharedCounter(redis), 60, 1, 100);
        MockMvc mvc = mvc(accountService, challengeEnabled,
                new ConfiguredZoneDirectory(challengeEnabled.zones()), challengeService, shared);
        String body = "{\"platform\":\"sdk\",\"token\":\"openid-1\",\"facilityId\":\"device-a\"}";
        mvc.perform(post("/login/1/auth").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        String challengeBody = mvc.perform(post("/login/1/auth").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.reason").value("CHALLENGE_REQUIRED"))
                .andExpect(jsonPath("$.challengeToken").isString())
                .andExpect(jsonPath("$.challengePrefix").isString())
                .andReturn().getResponse().getContentAsString();
        tools.jackson.databind.JsonNode challenge =
                tools.jackson.databind.json.JsonMapper.builder().build().readTree(challengeBody);
        String token = challenge.get("challengeToken").asString();
        String prefix = challenge.get("challengePrefix").asString();
        int difficulty = Integer.parseInt(challenge.get("difficultyBits").asString());
        String nonce = solve(prefix, difficulty);

        mvc.perform(post("/login/1/challenge").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"" + token + "\",\"nonce\":\"" + nonce + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.passed").value(true));
        // 通过后同一地址的登录不再被挑战。
        mvc.perform(post("/login/1/auth").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
    }

    @Test
    void challengeEndpointRejectsInvalidSolution() throws Exception {
        LoginProperties challengeEnabled = new LoginProperties(properties.session(), properties.redis(),
                properties.zones(), properties.account(), properties.resource(),
                LoginProperties.RateLimit.disabled(), properties.channel(), properties.ipRisk(),
                new LoginProperties.Challenge(true, 8, 300, 1800), properties.trust(), properties.product(), properties.mobile(), LoginProperties.Canary.disabled(), LoginProperties.PackageState.DEFAULT, LoginProperties.Risk.DEFAULT, List.of());
        MockMvc mvc = mvc(accountService, challengeEnabled,
                new ConfiguredZoneDirectory(challengeEnabled.zones()),
                new com.zyd.game.loginserver.challenge.ChallengeService(redis, tokens, 8, 300, 1800));
        mvc.perform(post("/login/1/challenge").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"token\":\"unknown\",\"nonce\":\"0\"}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void trustTierIsReportedWhenEnabled() throws Exception {
        LoginProperties trustEnabled = new LoginProperties(properties.session(), properties.redis(),
                properties.zones(), properties.account(), properties.resource(),
                LoginProperties.RateLimit.disabled(), properties.channel(), properties.ipRisk(),
                LoginProperties.Challenge.disabled(), new LoginProperties.Trust(true, 1, 3),
                properties.product(), properties.mobile(), LoginProperties.Canary.disabled(), LoginProperties.PackageState.DEFAULT, LoginProperties.Risk.DEFAULT, List.of());
        com.zyd.game.loginserver.trust.TrustStateService trust =
                new com.zyd.game.loginserver.trust.TrustStateService(redis,
                        new com.zyd.game.risk.AccountTrustPolicy(1, 3), 3600, clock);
        MockMvc mvc = mvc(accountService, trustEnabled, new ConfiguredZoneDirectory(trustEnabled.zones()),
                null, null, trust);
        mvc.perform(post("/login/1/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"openid-1\",\"facilityId\":\"device-a\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.trustTier").value("TRUSTED"));
    }

    @Test
    void trustTierIsAbsentWhenDisabled() throws Exception {
        mvc().perform(post("/login/1/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"openid-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.trustTier").doesNotExist());
    }

    @Test
    void loginIssuesTwoScopedTicketsAndAccountState() throws Exception {
        mvc().perform(post("/login/1/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"openid-1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountId").value(ACCOUNT_ID))
                .andExpect(jsonPath("$.loginTicket").isString())
                .andExpect(jsonPath("$.idCardTicket").isString())
                .andExpect(jsonPath("$.firstLogin").value(false))
                .andExpect(jsonPath("$.hadAuth").value(true))
                .andExpect(jsonPath("$.isAdult").value(true));
    }

    @Test
    void loginRejectsBlankToken() throws Exception {
        mvc().perform(post("/login/1/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void loginRejectsPlatformLongerThanRpcContract() throws Exception {
        mvc().perform(post("/login/1/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"" + "p".repeat(33) + "\",\"token\":\"openid-1\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void chooseWithoutTicketIsUnauthorized() throws Exception {
        mvc().perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"zoneId\":1}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void chooseRejectsExplicitAccountIdEvenWithValidTicket() throws Exception {
        String ticket = loginTicket();
        mvc().perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"accountId\":999,\"zoneId\":1}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void chooseRejectsDuplicateJsonFields() throws Exception {
        String ticket = loginTicket();
        mvc().perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"zoneId\":999,\"zoneId\":1}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void idCardTicketCannotChoose() throws Exception {
        String ticket = idCardTickets.issue(ACCOUNT_ID);
        mvc().perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void chooseUsesResolvedEffectiveZoneAndCreatedFlag() throws Exception {
        String ticket = loginTicket();
        AccountService merged = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                return new AccountResolveReply(ACCOUNT_ID, false, false, false);
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                return UserResolveReply.ok(USER_ID, true, 18, 18, "10.0.0.18:60201");
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                throw new AssertionError("choose 不应调用角色列表");
            }
        };
        mvc(merged, properties).perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(USER_ID))
                .andExpect(jsonPath("$.accountId").value(ACCOUNT_ID))
                .andExpect(jsonPath("$.zoneId").value(18))
                .andExpect(jsonPath("$.zoneUnitId").value(18))
                .andExpect(jsonPath("$.hostPort").value("10.0.0.18:60201"))
                .andExpect(jsonPath("$.createdUser").value(true));
        org.junit.jupiter.api.Assertions.assertEquals("18_18_10.0.0.18:60201", redis.get("sloc_" + USER_ID));
    }

    @Test
    void chooseRejectsClosedZoneFromOwner() throws Exception {
        String ticket = loginTicket();
        AccountService closed = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                return new AccountResolveReply(ACCOUNT_ID, false, false, false);
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                return UserResolveReply.rejected(UserResolveOutcome.ZONE_FULL);
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                throw new AssertionError("choose 不应调用角色列表");
            }
        };
        mvc(closed, properties).perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.reason").value("ZONE_FULL"));
    }

    @Test
    void chooseRejectsRegisterLimitFromOwner() throws Exception {
        String ticket = loginTicket();
        AccountService limited = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                return new AccountResolveReply(ACCOUNT_ID, false, false, false);
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                return UserResolveReply.rejected(UserResolveOutcome.ZONE_REGISTER_LIMIT);
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                throw new AssertionError("choose 不应调用角色列表");
            }
        };
        mvc(limited, properties).perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.reason").value("ZONE_REGISTER_LIMIT"));
    }

    @Test
    void chooseReportsUnavailableAccountContract() throws Exception {
        String ticket = loginTicket();
        AccountService unavailable = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                throw new IllegalStateException("no contract");
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                throw new IllegalStateException("no contract");
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                throw new AssertionError("choose 不应调用角色列表");
            }
        };
        mvc(unavailable, properties).perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void ticketStoreFailuresAreServiceUnavailable() throws Exception {
        redis.failReads = true;
        mvc().perform(post("/login/1/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"openid-1\"}"))
                .andExpect(status().isServiceUnavailable());

        redis.failReads = false;
        String ticket = loginTicket();
        redis.failReads = true;
        mvc().perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void chooseUsesRoutePeerForUserResolution() throws Exception {
        String ticket = loginTicket();
        List<String> peers = new java.util.ArrayList<>();
        AccountService routing = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                return new AccountResolveReply(ACCOUNT_ID, false, false, false);
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                peers.add(peer);
                return UserResolveReply.ok(USER_ID, false, 18, 18, "10.0.0.18:60201");
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                throw new AssertionError("choose 不应调用角色列表");
            }
        };
        LoginProperties.Zone routed = new LoginProperties.Zone(17, 18, "s17", "10.0.0.17:7017",
                false, "peer18:16210");
        LoginProperties configured = new LoginProperties(properties.session(), properties.redis(),
                List.of(routed), properties.account(), properties.resource(), properties.rateLimit(),
                properties.channel(), properties.ipRisk(), properties.challenge(), properties.trust(), properties.product(), properties.mobile(), LoginProperties.Canary.disabled(), LoginProperties.PackageState.DEFAULT, LoginProperties.Risk.DEFAULT, List.of());

        mvc(routing, configured).perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"zoneId\":17}"))
                .andExpect(status().isOk());

        assertEquals(List.of("peer18:16210"), peers);
    }

    @Test
    void canaryGroupSeesOnlyItsZonesAndCannotChooseHiddenZone() throws Exception {
        String ticket = loginTicket();
        LoginProperties.Canary canary = new LoginProperties.Canary(true, java.util.Map.of("canary-a", 100),
                java.util.Map.of(), "canary:", java.util.Map.of());
        LoginProperties.Zone common = new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true, "10.0.0.1:7001");
        LoginProperties.Zone canaryOnly = new LoginProperties.Zone(2, 22, "s2", "10.0.0.2:7002", true, "10.0.0.2:7002",
                "canary:canary-a");
        LoginProperties configured = new LoginProperties(properties.session(), properties.redis(),
                List.of(common, canaryOnly), properties.account(), properties.resource(), properties.rateLimit(),
                properties.channel(), properties.ipRisk(), properties.challenge(), properties.trust(),
                properties.product(), properties.mobile(), canary, LoginProperties.PackageState.DEFAULT, LoginProperties.Risk.DEFAULT, List.of());
        com.zyd.game.loginserver.zone.CanaryRouter router =
                new com.zyd.game.loginserver.zone.CanaryRouter(canary);
        MockMvc mvc = mvc(accountService, configured, new ConfiguredZoneDirectory(configured.zones()), null,
                null, null, router);

        // 100% 灰度：列表同时能看到灰度区，并回显组名。
        mvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"clientVersion\":\"1.0.0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.canaryGroup").value("canary-a"))
                .andExpect(jsonPath("$.zones.length()").value(2));

        // 默认组看不到灰度区。
        MockMvc defaultMvc = mvc(accountService, configured, new ConfiguredZoneDirectory(configured.zones()),
                null, null, null, new com.zyd.game.loginserver.zone.CanaryRouter(
                        new LoginProperties.Canary(false, java.util.Map.of(),
                                java.util.Map.of(), "canary:", java.util.Map.of())));
        defaultMvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.canaryGroup").value("default"))
                .andExpect(jsonPath("$.zones.length()").value(1));

        // 直接选被隐藏的区服必须拒绝（不能绕过列表筛选）。
        defaultMvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"zoneId\":2}"))
                .andExpect(status().isForbidden());
    }

    @Test
    void groupMetricsCountZonesAndChooseRejectionsByGroup() throws Exception {
        String ticket = loginTicket();
        LoginProperties.Canary canary = new LoginProperties.Canary(true, java.util.Map.of("canary-a", 100),
                java.util.Map.of(), "canary:", java.util.Map.of());
        LoginProperties.Zone common = new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true, "10.0.0.1:7001");
        LoginProperties.Zone hiddenForA = new LoginProperties.Zone(2, 22, "s2", "10.0.0.2:7002", true, "10.0.0.2:7002",
                "canary:canary-b");
        LoginProperties configured = new LoginProperties(properties.session(), properties.redis(),
                List.of(common, hiddenForA), properties.account(), properties.resource(), properties.rateLimit(),
                properties.channel(), properties.ipRisk(), properties.challenge(), properties.trust(),
                properties.product(), properties.mobile(), canary, LoginProperties.PackageState.DEFAULT,
                LoginProperties.Risk.DEFAULT, List.of());
        GroupMetrics metrics = new GroupMetrics();
        MockMvc mvc = mvc(accountService, configured, new ConfiguredZoneDirectory(configured.zones()),
                null, null, null,
                new com.zyd.game.loginserver.zone.CanaryRouter(canary),
                com.zyd.game.loginserver.zone.PackageVisibility.disabled(1), metrics);

        mvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"clientVersion\":\"1.0.0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.canaryGroup").value("canary-a"));
        mvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
                .andExpect(status().isOk());
        // 选被灰度隐藏的区服：拒绝必须记到 canary-a 的 ZONE_CANARY_HIDDEN
        mvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"zoneId\":2}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason").value("ZONE_CANARY_HIDDEN"));

        GroupMetrics.Snapshot snapshot = metrics.snapshot();
        GroupMetrics.LoginGroupMetrics group = snapshot.loginGroups().stream()
                .filter(row -> row.canaryGroup().equals("canary-a")).findFirst().orElseThrow();
        assertEquals(1L, group.zoneListTotal());
        assertEquals(0L, group.zoneListFailed());
        assertEquals(2L, group.chooseTotal());
        assertEquals(1L, group.chooseOk());
        assertEquals(1L, group.chooseRejected());
        assertEquals(0L, group.chooseFailed());
        assertEquals(1L, group.rejectedReasons().get("ZONE_CANARY_HIDDEN"));
    }

    @Test
    void missingResourcePeerFailsBeforeCallingOwner() throws Exception {
        String ticket = loginTicket();
        AccountService routing = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                return new AccountResolveReply(ACCOUNT_ID, false, false, false);
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                throw new AssertionError("缺 peer 时不能调用 owner");
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                throw new AssertionError("choose 不应调用角色列表");
            }
        };
        LoginProperties.Zone broken = new LoginProperties.Zone(17, 18, "s17", "10.0.0.17:7017",
                false, "");
        LoginProperties configured = new LoginProperties(properties.session(), properties.redis(),
                List.of(broken), properties.account(), properties.resource(), properties.rateLimit(),
                properties.channel(), properties.ipRisk(), properties.challenge(), properties.trust(), properties.product(), properties.mobile(), LoginProperties.Canary.disabled(), LoginProperties.PackageState.DEFAULT, LoginProperties.Risk.DEFAULT, List.of());

        com.zyd.game.loginserver.zone.ZoneDirectory brokenDirectory =
                new com.zyd.game.loginserver.zone.ZoneDirectory() {
                    @Override
                    public List<LoginProperties.Zone> all() {
                        return configured.zones();
                    }

                    @Override
                    public java.util.Optional<LoginProperties.Zone> find(int zoneId) {
                        return java.util.Optional.of(configured.zones().get(0));
                    }

                    @Override
                    public java.util.Optional<com.zyd.game.loginserver.zone.ZoneRoute> route(int zoneId) {
                        return java.util.Optional.of(com.zyd.game.loginserver.zone.ZoneRoute.unavailable(17, 18, 1L));
                    }

                    @Override
                    public long routeVersion() {
                        return 1L;
                    }
                };
        mvc(routing, configured, brokenDirectory)
                .perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\",\"zoneId\":17}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.reason").value("ZONE_PEER_UNAVAILABLE"));
    }

    @Test
    void rolesRequireTicketAndRejectExplicitAccountId() throws Exception {
        mvc().perform(post("/login/1/roles").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        String ticket = loginTicket();
        mvc().perform(post("/login/1/roles").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"accountId\":999}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void rolesReturnOnlyTicketAccountsMappings() throws Exception {
        String ticket = loginTicket();
        java.util.List<Long> requestedAccounts = new java.util.ArrayList<>();
        AccountService rolesService = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                return new AccountResolveReply(ACCOUNT_ID, false, false, false);
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                throw new AssertionError("roles 不应调用选服");
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                requestedAccounts.add(request.accountId());
                return new com.zyd.game.rpc.account.UserRolesReply(java.util.List.of(
                        new com.zyd.game.rpc.account.UserRoleSummary(17, USER_ID, 1234L, true, null),
                        new com.zyd.game.rpc.account.UserRoleSummary(18, 8L, 0L, false, null)));
            }
        };

        mvc(rolesService, properties).perform(post("/login/1/roles").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles.length()").value(2))
                .andExpect(jsonPath("$.roles[0].zoneId").value(17))
                .andExpect(jsonPath("$.roles[0].userId").value(USER_ID))
                .andExpect(jsonPath("$.roles[0].lastLoginTimeMs").value(1234))
                .andExpect(jsonPath("$.roles[0].dataAvailable").value(true))
                .andExpect(jsonPath("$.roles[1].dataAvailable").value(false));
        assertEquals(java.util.List.of(ACCOUNT_ID), requestedAccounts);
    }

    @Test
    void rolesPassNameAndZoneFiltersFromVerifiedTicket() throws Exception {
        String ticket = loginTicket();
        java.util.List<com.zyd.game.rpc.account.UserRolesRequest> requests = new java.util.ArrayList<>();
        AccountService rolesService = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                return new AccountResolveReply(ACCOUNT_ID, false, false, false);
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                throw new AssertionError("roles 不应调用选服");
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                requests.add(request);
                return new com.zyd.game.rpc.account.UserRolesReply(java.util.List.of(
                        new com.zyd.game.rpc.account.UserRoleSummary(17, USER_ID, 1234L, true, "Cloud云长")));
            }
        };

        mvc(rolesService, properties).perform(post("/login/1/roles").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket
                                + "\",\"roleName\":\" 云长 \",\"zoneId\":17}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles.length()").value(1))
                .andExpect(jsonPath("$.roles[0].roleName").value("Cloud云长"));

        assertEquals(1, requests.size());
        assertEquals(ACCOUNT_ID, requests.get(0).accountId());
        assertEquals("云长", requests.get(0).roleName());
        assertEquals(17, requests.get(0).zoneId());

        mvc(rolesService, properties).perform(post("/login/1/roles").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":-1}"))
                .andExpect(status().isBadRequest());
        mvc(rolesService, properties).perform(post("/login/1/roles").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket
                                + "\",\"roleName\":\"角角角角角角角角角角角角角角角角角角角角角角角角角\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void roleServiceFailureIs503() throws Exception {
        String ticket = loginTicket();
        AccountService broken = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                return new AccountResolveReply(ACCOUNT_ID, false, false, false);
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                throw new AssertionError();
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                throw new IllegalStateException("db unavailable");
            }
        };

        mvc(broken, properties).perform(post("/login/1/roles").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\"}"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void zonesRequireLoginTicket() throws Exception {
        mvc().perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        String ticket = loginTicket();
        mvc().perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(2))
                .andExpect(jsonPath("$.lastLoginStatus").value("NONE"))
                .andExpect(jsonPath("$.lastLoginZoneId").value(0));
    }

    @Test
    void zonesAnnotateLatestRoleLogin() throws Exception {
        String ticket = loginTicket();
        java.util.List<com.zyd.game.rpc.account.UserRolesRequest> requests = new java.util.ArrayList<>();
        AccountService service = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                return new AccountResolveReply(ACCOUNT_ID, false, false, false);
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                throw new AssertionError();
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                requests.add(request);
                return new com.zyd.game.rpc.account.UserRolesReply(List.of(
                        new com.zyd.game.rpc.account.UserRoleSummary(1, 10000001L, 1000L, true, "first"),
                        new com.zyd.game.rpc.account.UserRoleSummary(2, 20000001L, 2000L, true, "second"),
                        new com.zyd.game.rpc.account.UserRoleSummary(1, 10000002L, 0L, false, null)));
            }
        };

        mvc(service, properties).perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.lastLoginStatus").value("AVAILABLE"))
                .andExpect(jsonPath("$.lastLoginZoneId").value(2))
                .andExpect(jsonPath("$.lastLoginAtMs").value(2000))
                .andExpect(jsonPath("$.zones[0].lastLogin").value(false))
                .andExpect(jsonPath("$.zones[1].lastLogin").value(true));
        assertEquals(ACCOUNT_ID, requests.get(0).accountId());
    }

    @Test
    void zonesRemainAvailableWhenLastLoginLookupFails() throws Exception {
        String ticket = loginTicket();
        AccountService broken = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                return new AccountResolveReply(ACCOUNT_ID, false, false, false);
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                throw new AssertionError();
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                throw new IllegalStateException("role db unavailable");
            }
        };

        mvc(broken, properties).perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"packageId\":\"1\",\"loginTicket\":\"" + ticket + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(2))
                .andExpect(jsonPath("$.lastLoginStatus").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.lastLoginZoneId").value(0))
                .andExpect(jsonPath("$.lastLoginAtMs").value(0));
    }

    @Test
    void zonesAndChooseRequireValidPackageId() throws Exception {
        String ticket = loginTicket();
        mvc().perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\"}"))
                .andExpect(status().isBadRequest());
        mvc().perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"packageId\":\"01\"}"))
                .andExpect(status().isBadRequest());
        mvc().perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"packageId\":\"abc\"}"))
                .andExpect(status().isBadRequest());
        mvc().perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void packageRulesFilterZonesAndGuardChoose() throws Exception {
        LoginProperties.Zone z1 = new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true, "10.0.0.1:7001", "vip");
        LoginProperties.Zone z2 = new LoginProperties.Zone(2, 22, "s2", "10.0.0.2:7002", true, "10.0.0.2:7002", "internal");
        LoginProperties.Zone z3 = new LoginProperties.Zone(3, 33, "s3", "10.0.0.3:7003", true, "10.0.0.3:7003", "vip#gold");
        LoginProperties.Zone z4 = new LoginProperties.Zone(4, 44, "s4", "10.0.0.4:7004", true, "10.0.0.4:7004", "");
        LoginProperties packageProps = new LoginProperties(properties.session(), properties.redis(),
                List.of(z1, z2, z3, z4), properties.account(), properties.resource(), properties.rateLimit(),
                properties.channel(), properties.ipRisk(), properties.challenge(), properties.trust(),
                properties.product(), properties.mobile(), LoginProperties.Canary.disabled(),
                LoginProperties.PackageState.DEFAULT, LoginProperties.Risk.DEFAULT, List.of());
        com.zyd.game.loginserver.zone.PackageVisibility visibility = visibility(List.of(
                packageRow("1", "vip", "gold", "internal"),
                packageRow("2", "", "gold", "internal")));
        MockMvc pkgMvc = mvc(accountService, packageProps,
                new ConfiguredZoneDirectory(packageProps.zones()), null, null, null, null, visibility);
        String ticket = loginTicket();

        // 包 1：allowed=vip, hidden=gold, deny=internal；z3(vip#gold) 命中 allowed 后隐藏；z4 无标签未命中 allowed 被拒。
        pkgMvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"packageId\":\"1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(1))
                .andExpect(jsonPath("$.zones[0].zoneId").value(1));

        // 包 2：allowed 为空，z3(gold) 仅隐藏展示但仍可直接选服。
        pkgMvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"packageId\":\"2\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(2));

        // Deny / 未命中 Allowed 的区服选服被拒。
        pkgMvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":2,\"packageId\":\"1\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason").value("ZONE_PACKAGE_DENIED"));
        // z3(vip#gold) 命中 Allowed(vip) 后命中 Hidden(gold)：仅隐藏展示，允许直接选服。
        pkgMvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":3,\"packageId\":\"1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zoneId").value(3));
        pkgMvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":4,\"packageId\":\"1\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason").value("ZONE_PACKAGE_DENIED"));

        // 隐藏区服允许直接选服。
        pkgMvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":3,\"packageId\":\"2\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zoneId").value(3));
    }

    @Test
    void missingPackageStateFailsOpen() throws Exception {
        LoginProperties.Zone z1 = new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true, "10.0.0.1:7001", "vip");
        LoginProperties.Zone z2 = new LoginProperties.Zone(2, 22, "s2", "10.0.0.2:7002", true, "10.0.0.2:7002", "internal");
        LoginProperties packageProps = new LoginProperties(properties.session(), properties.redis(),
                List.of(z1, z2), properties.account(), properties.resource(), properties.rateLimit(),
                properties.channel(), properties.ipRisk(), properties.challenge(), properties.trust(),
                properties.product(), properties.mobile(), LoginProperties.Canary.disabled(),
                LoginProperties.PackageState.DEFAULT, LoginProperties.Risk.DEFAULT, List.of());
        com.zyd.game.loginserver.zone.PackageVisibility visibility = visibility(List.of());
        MockMvc pkgMvc = mvc(accountService, packageProps,
                new ConfiguredZoneDirectory(packageProps.zones()), null, null, null, null, visibility);
        String ticket = loginTicket();
        pkgMvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"packageId\":\"99\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(2));
        pkgMvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":2,\"packageId\":\"99\"}"))
                .andExpect(status().isOk());
    }

    private static final class FixedDirectory implements com.zyd.game.loginserver.zone.ZoneDirectory {
        private final List<LoginProperties.Zone> zones;
        private final java.util.Map<Integer, com.zyd.game.loginserver.zone.ZoneRoute> routes;
        private final long routeVersion;

        FixedDirectory(List<LoginProperties.Zone> zones,
                       java.util.Map<Integer, com.zyd.game.loginserver.zone.ZoneRoute> routes,
                       long routeVersion) {
            this.zones = zones;
            this.routes = routes;
            this.routeVersion = routeVersion;
        }

        @Override
        public List<LoginProperties.Zone> all() {
            return zones;
        }

        @Override
        public java.util.Optional<LoginProperties.Zone> find(int zoneId) {
            return zones.stream().filter(zone -> zone.zoneId() == zoneId).findFirst();
        }

        @Override
        public java.util.Optional<com.zyd.game.loginserver.zone.ZoneRoute> route(int zoneId) {
            return java.util.Optional.ofNullable(routes.get(zoneId));
        }

        @Override
        public long routeVersion() {
            return routeVersion;
        }
    }

    private LoginProperties withZones(List<LoginProperties.Zone> zones) {
        return new LoginProperties(properties.session(), properties.redis(), zones, properties.account(),
                properties.resource(), properties.rateLimit(), properties.channel(), properties.ipRisk(),
                properties.challenge(), properties.trust(), properties.product(), properties.mobile(),
                LoginProperties.Canary.disabled(), LoginProperties.PackageState.DEFAULT,
                LoginProperties.Risk.DEFAULT, List.of());
    }

    @Test
    void zonesShowRouteVersionAndUpdateRequiredForOldClient() throws Exception {
        String ticket = loginTicket();
        LoginProperties.Zone z1 = new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true,
                "10.0.0.1:7101");
        LoginProperties props = withZones(List.of(z1));
        java.util.Map<Integer, com.zyd.game.loginserver.zone.ZoneRoute> routes = java.util.Map.of(
                1, com.zyd.game.loginserver.zone.ZoneRoute.available(1, 11, "10.0.0.1:7101", "r1", 2L,
                        "b-shell-2026-12-24-abc", "1.2.0", 5L));
        MockMvc mvc = mvc(accountService, props, new FixedDirectory(props.zones(), routes, 5L));

        mvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"packageId\":\"1\","
                                + "\"clientVersion\":\"1.1.0\","
                                + "\"clientAssetBuild\":\"b-shell-2026-12-24-abc\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.routeVersion").value(5))
                .andExpect(jsonPath("$.zones[0].state").value("UPDATE_REQUIRED"))
                .andExpect(jsonPath("$.zones[0].selectable").value(false))
                .andExpect(jsonPath("$.zones[0].releaseGroup").value("r1"))
                .andExpect(jsonPath("$.zones[0].minClientVersion").value("1.2.0"))
                .andExpect(jsonPath("$.zones[0].minClientAsset").value("b-shell-2026-12-24-abc"));

        mvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"packageId\":\"1\","
                                + "\"clientVersion\":\"1.2.0\","
                                + "\"clientAssetBuild\":\"b-shell-2026-12-24-abc\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones[0].state").value("OPEN"))
                .andExpect(jsonPath("$.zones[0].selectable").value(true));
    }

    @Test
    void chooseRejectsOldClientWith403AndWritesAudit() throws Exception {
        String ticket = loginTicket();
        LoginProperties.Zone z1 = new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true,
                "10.0.0.1:7101");
        LoginProperties props = withZones(List.of(z1));
        java.util.Map<Integer, com.zyd.game.loginserver.zone.ZoneRoute> routes = java.util.Map.of(
                1, com.zyd.game.loginserver.zone.ZoneRoute.available(1, 11, "10.0.0.1:7101", "r1", 2L,
                        "b-shell-2026-12-24-abc", "1.2.0", 5L));
        AccountService mustNotCallOwner = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                throw new AssertionError("版本门槛拒绝前不应调用账号契约");
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                throw new AssertionError("版本门槛拒绝前不能调用 owner");
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                throw new AssertionError("choose 不应调用角色列表");
            }
        };
        MockMvc mvc = mvc(mustNotCallOwner, props, new FixedDirectory(props.zones(), routes, 5L));

        mvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"packageId\":\"1\","
                                + "\"zoneId\":1,\"clientVersion\":\"1.1.0\","
                                + "\"clientAssetBuild\":\"b-shell-2026-12-24-abc\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason").value("CLIENT_VERSION_TOO_OLD"));
        // 缺 clientAssetBuild：非空门槛下同样拒绝（不存在空门槛放行）
        mvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"packageId\":\"1\","
                                + "\"zoneId\":1,\"clientVersion\":\"1.2.0\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason").value("CLIENT_VERSION_TOO_OLD"));
    }

    @Test
    void chooseAllowsClientSatisfyingVersionAndAssetGate() throws Exception {
        String ticket = loginTicket();
        LoginProperties.Zone z1 = new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true,
                "10.0.0.1:7101");
        LoginProperties props = withZones(List.of(z1));
        java.util.List<String> peers = new java.util.ArrayList<>();
        AccountService routing = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                return new AccountResolveReply(ACCOUNT_ID, false, false, false);
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                peers.add(peer);
                return UserResolveReply.ok(USER_ID, false, 1, 11, "10.0.0.1:7001");
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                throw new AssertionError("choose 不应调用角色列表");
            }
        };
        java.util.Map<Integer, com.zyd.game.loginserver.zone.ZoneRoute> routes = java.util.Map.of(
                1, com.zyd.game.loginserver.zone.ZoneRoute.available(1, 11, "10.0.0.1:7101", "r1", 2L,
                        "b-shell-2026-12-24-abc", "1.2.0", 5L));
        MockMvc mvc = mvc(routing, props, new FixedDirectory(props.zones(), routes, 5L));

        mvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"packageId\":\"1\","
                                + "\"zoneId\":1,\"clientVersion\":\"1.2.0\","
                                + "\"clientAssetBuild\":\"b-shell-2026-12-24-abc\"}"))
                .andExpect(status().isOk());
        assertEquals(List.of("10.0.0.1:7101"), peers);
    }

    @Test
    void chooseHeldRouteReturnsServiceHeldAndWritesAudit() throws Exception {
        String ticket = loginTicket();
        LoginProperties.Zone z1 = new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true,
                "10.0.0.1:7101");
        LoginProperties props = withZones(List.of(z1));
        AccountService mustNotCallOwner = new AccountService() {
            @Override
            public AccountResolveReply resolveOrCreateAccount(String p, int c, String t) {
                throw new AssertionError("HELD 快速拒绝不应调用账号契约");
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                throw new AssertionError("HELD 快速拒绝不能调用 owner");
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                throw new AssertionError("choose 不应调用角色列表");
            }
        };
        java.util.Map<Integer, com.zyd.game.loginserver.zone.ZoneRoute> routes = java.util.Map.of(
                1, com.zyd.game.loginserver.zone.ZoneRoute.held(1, 11, "10.0.0.1:7101", "r1", 2L,
                        "b-shell-2026-12-24-abc", "1.2.0", 5L));
        MockMvc mvc = mvc(mustNotCallOwner, props, new FixedDirectory(props.zones(), routes, 5L));

        mvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"packageId\":\"1\","
                                + "\"zoneId\":1,\"clientVersion\":\"1.2.0\","
                                + "\"clientAssetBuild\":\"b-shell-2026-12-24-abc\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.reason").value("SERVICE_HELD"));
    }

    @Test
    void zonesShowHeldAndUnavailableStatesNotSelectable() throws Exception {
        String ticket = loginTicket();
        LoginProperties.Zone z1 = new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true,
                "10.0.0.1:7101");
        LoginProperties.Zone z2 = new LoginProperties.Zone(2, 22, "s2", "10.0.0.2:7002", true,
                "10.0.0.2:7102");
        LoginProperties props = withZones(List.of(z1, z2));
        java.util.Map<Integer, com.zyd.game.loginserver.zone.ZoneRoute> routes = new java.util.HashMap<>();
        routes.put(1, com.zyd.game.loginserver.zone.ZoneRoute.held(1, 11, "10.0.0.1:7101", "r1", 2L,
                "b-shell-2026-12-24-abc", "", 5L));
        routes.put(2, com.zyd.game.loginserver.zone.ZoneRoute.unavailable(2, 22, 5L));
        MockMvc mvc = mvc(accountService, props, new FixedDirectory(props.zones(), routes, 5L));

        mvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"packageId\":\"1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones[0].state").value("HELD"))
                .andExpect(jsonPath("$.zones[0].selectable").value(false))
                .andExpect(jsonPath("$.zones[1].state").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.zones[1].selectable").value(false));
    }
    private static final class FlakyRedis extends FakeRedisNode {
        private boolean failReads;

        @Override
        public String get(String key) {
            if (failReads) {
                throw new IllegalStateException("redis unavailable");
            }
            return super.get(key);
        }
    }
}
