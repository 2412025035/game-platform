package com.zyd.game.loginserver.api;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.account.IdCardService;
import com.zyd.game.loginserver.session.IdCardTicketStore;
import com.zyd.game.loginserver.session.LoginTicketStore;
import com.zyd.game.loginserver.session.SessionTokens;
import com.zyd.game.loginserver.testsupport.FakeRedisNode;
import com.zyd.game.rpc.account.AuthIdCardOutcome;
import com.zyd.game.rpc.account.AuthIdCardReply;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AuthIdCardControllerTest {

    private final FlakyRedis redis = new FlakyRedis();
    private final IdCardTicketStore tickets = new IdCardTicketStore(redis, new SessionTokens(), 300);
    private final LoginTicketStore loginTickets = new LoginTicketStore(redis, new SessionTokens(), 300);
    private final LoginProperties properties = new LoginProperties(
            new LoginProperties.Session(3600),
            new LoginProperties.Redis("session", "127.0.0.1", 6379, 0, 8, 4, 1000, 1000, 1000),
            java.util.List.of(), new LoginProperties.Account("", "", 1000),
            new LoginProperties.Resource("", "", "", "", 60_000L),
            LoginProperties.RateLimit.disabled(), LoginProperties.Channel.none(), LoginProperties.IpRisk.disabled(),
            LoginProperties.Challenge.disabled(), LoginProperties.Trust.disabled(), "testgame", LoginProperties.Mobile.DEFAULT, LoginProperties.Canary.disabled(), LoginProperties.PackageState.DEFAULT, LoginProperties.Risk.DEFAULT, List.of());

    private static IdCardService reply(AuthIdCardOutcome outcome) {
        return request -> new AuthIdCardReply(outcome, outcome == AuthIdCardOutcome.OK);
    }

    private static String body(String ticket) {
        return "{\"idCardTicket\":\"" + ticket + "\",\"name\":\"张三\",\"idCard\":\"110101199001011234\"}";
    }

    private MockMvc mvc(IdCardService service) {
        tools.jackson.databind.json.JsonMapper.Builder jsonBuilder =
                tools.jackson.databind.json.JsonMapper.builder();
        new com.zyd.game.loginserver.config.JacksonConfig().strictLoginJson().customize(jsonBuilder);
        com.zyd.game.loginserver.audit.AuditLog auditLog = new com.zyd.game.loginserver.audit.AuditLog(1);
        com.zyd.game.loginserver.zone.PackageVisibility packageVisibility =
                com.zyd.game.loginserver.zone.PackageVisibility.disabled(1);
        AuthIdCardController controller = new AuthIdCardController(tickets, service,
                new com.zyd.game.loginserver.ratelimit.RateLimiter(properties.rateLimit(), System::nanoTime),
                auditLog, properties);
        com.zyd.game.loginserver.env.LoginEnvironment environment =
                new com.zyd.game.loginserver.env.LoginEnvironment(1, properties, redis,
                        new com.zyd.game.loginserver.zone.ConfiguredZoneDirectory(java.util.List.of()),
                        packageVisibility, null, controller, null, null);
        LoginGatewayController gateway = new LoginGatewayController(
                new com.zyd.game.loginserver.env.LoginEnvironmentRegistry(java.util.List.of(environment)));
        return MockMvcBuilders.standaloneSetup(gateway)
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new org.springframework.http.converter.json.JacksonJsonHttpMessageConverter(
                        jsonBuilder.build()))
                .build();
    }

    @Test
    void rejectsMissingTicket() throws Exception {
        mvc(reply(AuthIdCardOutcome.OK))
                .perform(post("/login/1/authIdCard").contentType(MediaType.APPLICATION_JSON)
                        .content(body("nope")))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void loginTicketCannotBeUsedForIdCard() throws Exception {
        String login = loginTickets.issue(100);
        mvc(reply(AuthIdCardOutcome.OK))
                .perform(post("/login/1/authIdCard").contentType(MediaType.APPLICATION_JSON).content(body(login)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void acceptsValidTicketAndConsumesIt() throws Exception {
        String ticket = tickets.issue(100);
        MockMvc mvc = mvc(reply(AuthIdCardOutcome.OK));
        mvc.perform(post("/login/1/authIdCard").contentType(MediaType.APPLICATION_JSON).content(body(ticket)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("OK"))
                .andExpect(jsonPath("$.adult").value(true));
        mvc.perform(post("/login/1/authIdCard").contentType(MediaType.APPLICATION_JSON).content(body(ticket)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void businessFailureIsStillOkAndConsumesTicket() throws Exception {
        String ticket = tickets.issue(100);
        mvc(reply(AuthIdCardOutcome.NAME_OR_ID_CARD_ERROR))
                .perform(post("/login/1/authIdCard").contentType(MediaType.APPLICATION_JSON).content(body(ticket)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("NAME_OR_ID_CARD_ERROR"));
        mvc(reply(AuthIdCardOutcome.OK))
                .perform(post("/login/1/authIdCard").contentType(MediaType.APPLICATION_JSON).content(body(ticket)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void oversizedFieldsAreRejectedAfterTicketConsumption() throws Exception {
        String ticket = tickets.issue(100);
        String oversizedName = "张".repeat(41);
        mvc(reply(AuthIdCardOutcome.OK))
                .perform(post("/login/1/authIdCard").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idCardTicket\":\"" + ticket + "\",\"name\":\"" + oversizedName
                                + "\",\"idCard\":\"110101199001011234\"}"))
                .andExpect(status().isBadRequest());
        mvc(reply(AuthIdCardOutcome.OK))
                .perform(post("/login/1/authIdCard").contentType(MediaType.APPLICATION_JSON).content(body(ticket)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void unavailableTicketStoreIsServiceUnavailable() throws Exception {
        String ticket = tickets.issue(100);
        redis.failReads = true;
        mvc(reply(AuthIdCardOutcome.OK))
                .perform(post("/login/1/authIdCard").contentType(MediaType.APPLICATION_JSON).content(body(ticket)))
                .andExpect(status().isServiceUnavailable());
    }

    @Test
    void unavailablePeerIsServiceUnavailable() throws Exception {
        String ticket = tickets.issue(100);
        IdCardService unavailable = request -> {
            throw new IllegalStateException("no contract");
        };
        mvc(unavailable)
                .perform(post("/login/1/authIdCard").contentType(MediaType.APPLICATION_JSON).content(body(ticket)))
                .andExpect(status().isServiceUnavailable());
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

        @Override
        public String getDel(String key) {
            if (failReads) {
                throw new IllegalStateException("redis unavailable");
            }
            return super.getDel(key);
        }
    }
}
