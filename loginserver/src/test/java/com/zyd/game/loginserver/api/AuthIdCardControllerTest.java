package com.zyd.game.loginserver.api;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.account.IdCardService;
import com.zyd.game.loginserver.session.SessionTokens;
import com.zyd.game.loginserver.session.WebSessionStore;
import com.zyd.game.loginserver.testsupport.FakeRedisNode;
import com.zyd.game.rpc.account.AuthIdCardOutcome;
import com.zyd.game.rpc.account.AuthIdCardReply;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 实名接口的 HTTP 语义：凭证缺失/无效拒绝、一次性消耗、业务失败仍是 200、对端不可用 503。
 */
class AuthIdCardControllerTest {

    private final FakeRedisNode redis = new FakeRedisNode();
    private final WebSessionStore webSessionStore = new WebSessionStore(redis, new SessionTokens(), 300);
    private final LoginProperties properties = new LoginProperties(
            new LoginProperties.Session(3600),
            new LoginProperties.Redis("session", "127.0.0.1", 6379, 8, 4, 1000, 1000, 1000),
            java.util.List.of(),
            new LoginProperties.Account("", "", 1000),
            new LoginProperties.Resource("", "", "", "", 60_000L),
            LoginProperties.RateLimit.disabled(),
            LoginProperties.Channel.none());

    private MockMvc mvc(IdCardService service) {
        return MockMvcBuilders.standaloneSetup(new AuthIdCardController(webSessionStore, service,
                new com.zyd.game.loginserver.ratelimit.RateLimiter(properties.rateLimit(), System::nanoTime),
                new com.zyd.game.loginserver.audit.AuditLog(), properties)).build();
    }

    private static IdCardService reply(AuthIdCardOutcome outcome) {
        return request -> new AuthIdCardReply(outcome, outcome == AuthIdCardOutcome.OK);
    }

    @Test
    void rejectsMissingWebSession() throws Exception {
        mvc(reply(AuthIdCardOutcome.OK))
                .perform(post("/login/authIdCard").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"webSessionId\":\"nope\",\"name\":\"张三\",\"idCard\":\"110101199001011234\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void acceptsValidWebSessionAndConsumesIt() throws Exception {
        String ws = webSessionStore.issue(100);
        MockMvc mvc = mvc(reply(AuthIdCardOutcome.OK));

        mvc.perform(post("/login/authIdCard").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"webSessionId\":\"" + ws + "\",\"name\":\"张三\",\"idCard\":\"110101199001011234\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("OK"))
                .andExpect(jsonPath("$.adult").value(true));

        // 一次性：同一个凭证不能再用。
        mvc.perform(post("/login/authIdCard").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"webSessionId\":\"" + ws + "\",\"name\":\"张三\",\"idCard\":\"110101199001011234\"}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void businessFailureIsStillOk() throws Exception {
        String ws = webSessionStore.issue(100);
        mvc(reply(AuthIdCardOutcome.NAME_OR_ID_CARD_ERROR))
                .perform(post("/login/authIdCard").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"webSessionId\":\"" + ws + "\",\"name\":\"张三\",\"idCard\":\"110101199001011234\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("NAME_OR_ID_CARD_ERROR"))
                .andExpect(jsonPath("$.adult").value(false));
    }

    @Test
    void unavailablePeerIsServiceUnavailable() throws Exception {
        String ws = webSessionStore.issue(100);
        IdCardService unavailable = request -> {
            throw new IllegalStateException("no contract");
        };
        mvc(unavailable)
                .perform(post("/login/authIdCard").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"webSessionId\":\"" + ws + "\",\"name\":\"张三\",\"idCard\":\"110101199001011234\"}"))
                .andExpect(status().isServiceUnavailable());
    }
}
