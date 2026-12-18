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

import static org.junit.jupiter.api.Assertions.assertEquals;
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
            new LoginProperties.Redis("session", "127.0.0.1", 6379, 8, 4, 1000, 1000, 1000),
            List.of(new LoginProperties.Zone(1, 11, "s1", "10.0.0.1:7001", true, null),
                    new LoginProperties.Zone(2, 22, "s2", "10.0.0.2:7002", false, null)),
            new LoginProperties.Account("", "", 1000), new LoginProperties.Resource("", "", "", "", 60_000L),
            LoginProperties.RateLimit.disabled(), LoginProperties.Channel.none(), LoginProperties.IpRisk.disabled());

    private final AccountService accountService = new AccountService() {
        @Override
        public AccountResolveReply resolveOrCreateAccount(String platform, int channelId, String thirdAccount) {
            return new AccountResolveReply(ACCOUNT_ID, false, true, true);
        }

        @Override
        public UserResolveReply resolveOrCreateUser(UserResolveRequest request) {
            return UserResolveReply.ok(USER_ID, true, request.zoneId(), 11, "10.0.0.1:7001");
        }

        @Override
        public com.zyd.game.rpc.account.UserRolesReply listRoles(long accountId) {
            return new com.zyd.game.rpc.account.UserRolesReply(java.util.List.of());
        }
    };

    private final LoginTicketStore loginTickets = new LoginTicketStore(redis, tokens, 300);
    private final IdCardTicketStore idCardTickets = new IdCardTicketStore(redis, tokens, 300);

    private MockMvc mvc(AccountService accounts, LoginProperties config) {
        return mvc(accounts, config, new ConfiguredZoneDirectory(config.zones()));
    }

    private MockMvc mvc(AccountService accounts, LoginProperties config,
                        com.zyd.game.loginserver.zone.ZoneDirectory directory) {
        LoginController controller = new LoginController(new PassthroughChannelVerifier(), accounts,
                directory, new RedisSessionStore(redis, tokens, clock, 3600),
                loginTickets, idCardTickets, new SessionLocationWriter(redis), config,
                new com.zyd.game.loginserver.ratelimit.RateLimiter(config.rateLimit(), System::nanoTime),
                new AuditLog());
        tools.jackson.databind.json.JsonMapper.Builder jsonBuilder =
                tools.jackson.databind.json.JsonMapper.builder();
        new JacksonConfig().strictLoginJson().customize(jsonBuilder);
        tools.jackson.databind.json.JsonMapper mapper = jsonBuilder.build();
        return MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new org.springframework.http.converter.json.JacksonJsonHttpMessageConverter(mapper))
                .build();
    }

    private MockMvc mvc() {
        return mvc(accountService, properties);
    }

    private String loginTicket() {
        return loginTickets.issue(ACCOUNT_ID);
    }

    @Test
    void enabledRateLimitRejectsAfterBurst() throws Exception {
        LoginProperties limited = new LoginProperties(properties.session(), properties.redis(),
                properties.zones(), properties.account(), properties.resource(),
                new LoginProperties.RateLimit(true, 1, 100, false), properties.channel(), properties.ipRisk());
        MockMvc mvc = mvc(accountService, limited);
        String body = "{\"platform\":\"sdk\",\"token\":\"openid-1\"}";
        mvc.perform(post("/login/auth").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk());
        mvc.perform(post("/login/auth").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isTooManyRequests());
    }

    @Test
    void loginIssuesTwoScopedTicketsAndAccountState() throws Exception {
        mvc().perform(post("/login/auth").contentType(MediaType.APPLICATION_JSON)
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
        mvc().perform(post("/login/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void loginRejectsPlatformLongerThanRpcContract() throws Exception {
        mvc().perform(post("/login/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"" + "p".repeat(33) + "\",\"token\":\"openid-1\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void chooseWithoutTicketIsUnauthorized() throws Exception {
        mvc().perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"zoneId\":1}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void chooseRejectsExplicitAccountIdEvenWithValidTicket() throws Exception {
        String ticket = loginTicket();
        mvc().perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"accountId\":999,\"zoneId\":1}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void chooseRejectsDuplicateJsonFields() throws Exception {
        String ticket = loginTicket();
        mvc().perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":999,\"zoneId\":1}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void idCardTicketCannotChoose() throws Exception {
        String ticket = idCardTickets.issue(ACCOUNT_ID);
        mvc().perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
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
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request) {
                return UserResolveReply.ok(USER_ID, true, 18, 18, "10.0.0.18:60201");
            }
        };
        mvc(merged, properties).perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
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
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request) {
                return UserResolveReply.rejected(UserResolveOutcome.ZONE_FULL);
            }
        };
        mvc(closed, properties).perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.reason").value("ZONE_FULL"));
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
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request) {
                throw new IllegalStateException("no contract");
            }
        };
        mvc(unavailable, properties).perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void ticketStoreFailuresAreServiceUnavailable() throws Exception {
        redis.failReads = true;
        mvc().perform(post("/login/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"openid-1\"}"))
                .andExpect(status().isServiceUnavailable());

        redis.failReads = false;
        String ticket = loginTicket();
        redis.failReads = true;
        mvc().perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":1}"))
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
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request) {
                throw new AssertionError("选服必须显式传入路由 peer");
            }

            @Override
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request, String peer) {
                peers.add(peer);
                return UserResolveReply.ok(USER_ID, false, 18, 18, "10.0.0.18:60201");
            }
        };
        LoginProperties.Zone routed = new LoginProperties.Zone(17, 18, "s17", "10.0.0.17:7017",
                false, "peer18:16210");
        LoginProperties configured = new LoginProperties(properties.session(), properties.redis(),
                List.of(routed), properties.account(), properties.resource(), properties.rateLimit(),
                properties.channel(), properties.ipRisk());

        mvc(routing, configured).perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":17}"))
                .andExpect(status().isOk());

        assertEquals(List.of("peer18:16210"), peers);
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
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request) {
                throw new AssertionError("缺 peer 时不能回落默认 owner");
            }
        };
        LoginProperties.Zone broken = new LoginProperties.Zone(17, 18, "s17", "10.0.0.17:7017",
                false, "");
        LoginProperties configured = new LoginProperties(properties.session(), properties.redis(),
                List.of(broken), properties.account(), properties.resource(), properties.rateLimit(),
                properties.channel(), properties.ipRisk());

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
                        return java.util.Optional.of(com.zyd.game.loginserver.zone.ZoneRoute.unavailable(17, 18));
                    }
                };
        mvc(routing, configured, brokenDirectory)
                .perform(post("/login/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":17}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.reason").value("ZONE_PEER_UNAVAILABLE"));
    }

    @Test
    void rolesRequireTicketAndRejectExplicitAccountId() throws Exception {
        mvc().perform(post("/login/roles").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        String ticket = loginTicket();
        mvc().perform(post("/login/roles").contentType(MediaType.APPLICATION_JSON)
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
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request) {
                throw new AssertionError("roles 不应调用选服");
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(long accountId) {
                requestedAccounts.add(accountId);
                return new com.zyd.game.rpc.account.UserRolesReply(java.util.List.of(
                        new com.zyd.game.rpc.account.UserRoleSummary(17, USER_ID, 1234L, true),
                        new com.zyd.game.rpc.account.UserRoleSummary(18, 8L, 0L, false)));
            }
        };

        mvc(rolesService, properties).perform(post("/login/roles").contentType(MediaType.APPLICATION_JSON)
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
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request) {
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

        mvc(rolesService, properties).perform(post("/login/roles").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket
                                + "\",\"roleName\":\" 云长 \",\"zoneId\":17}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.roles.length()").value(1))
                .andExpect(jsonPath("$.roles[0].roleName").value("Cloud云长"));

        assertEquals(1, requests.size());
        assertEquals(ACCOUNT_ID, requests.get(0).accountId());
        assertEquals("云长", requests.get(0).roleName());
        assertEquals(17, requests.get(0).zoneId());

        mvc(rolesService, properties).perform(post("/login/roles").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\",\"zoneId\":-1}"))
                .andExpect(status().isBadRequest());
        mvc(rolesService, properties).perform(post("/login/roles").contentType(MediaType.APPLICATION_JSON)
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
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request) {
                throw new AssertionError();
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(long accountId) {
                throw new IllegalStateException("db unavailable");
            }
        };

        mvc(broken, properties).perform(post("/login/roles").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\"}"))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void zonesRequireLoginTicket() throws Exception {
        mvc().perform(post("/login/zones").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        String ticket = loginTicket();
        mvc().perform(post("/login/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\"}"))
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
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request) {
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

        mvc(service, properties).perform(post("/login/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\"}"))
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
            public UserResolveReply resolveOrCreateUser(UserResolveRequest request) {
                throw new AssertionError();
            }

            @Override
            public com.zyd.game.rpc.account.UserRolesReply listRoles(
                    com.zyd.game.rpc.account.UserRolesRequest request) {
                throw new IllegalStateException("role db unavailable");
            }
        };

        mvc(broken, properties).perform(post("/login/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(2))
                .andExpect(jsonPath("$.lastLoginStatus").value("UNAVAILABLE"))
                .andExpect(jsonPath("$.lastLoginZoneId").value(0))
                .andExpect(jsonPath("$.lastLoginAtMs").value(0));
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
