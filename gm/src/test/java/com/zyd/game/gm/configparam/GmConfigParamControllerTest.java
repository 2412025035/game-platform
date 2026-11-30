package com.zyd.game.gm.configparam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.web.server.ResponseStatusException;

/**
 * 控制器的三条边界：操作员来自认证会话、失败映射（403 / 404 / 400）、缺请求体。
 *
 * <p>这里直接调控制器方法而不是走 MockMvc：Spring Boot 4.2 的 {@code @AutoConfigureMockMvc}
 * 不再随 starter-test 出现（见 {@code GmApplicationTest} 的注释），而真实的 HTTP 面
 * 已经由那一类用真端口覆盖。本类只钉「参数从哪来」与「异常映射成什么状态码」。
 */
class GmConfigParamControllerTest {

    private static final long NOW = 1_795_766_400_000L;

    private final FakeParams params = new FakeParams(NOW).base("activity", "openCost", "200");

    private GmConfigParamController controller(String... hotfixKeys) {
        GmConfigParamProperties properties =
                new GmConfigParamProperties(true, "dev", null, List.of(hotfixKeys), null, null);
        return new GmConfigParamController(
                new GmConfigParamService(params, params, properties, () -> NOW));
    }

    private static UsernamePasswordAuthenticationToken alice() {
        return new UsernamePasswordAuthenticationToken("alice", "n/a",
                AuthorityUtils.createAuthorityList("ROLE_GM_OPERATOR"));
    }

    @Test
    void putUsesOperatorFromAuthentication() {
        GmConfigParamView view = controller("activity.openCost")
                .override("activity", "openCost", new GmConfigParamRequest("180", "救火", null), alice());

        assertEquals("180", view.effectiveValue());
        assertEquals("alice", view.operator(), "操作员必须来自认证会话，不接受请求体里的身份");
        assertEquals("180", params.overrideOf("activity", "openCost").orElseThrow().value());
    }

    @Test
    void anonymousOrMissingAuthenticationIsForbidden() {
        AnonymousAuthenticationToken anonymous = new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS"));
        GmConfigParamController controller = controller("activity.openCost");

        ResponseStatusException anonymousError = assertThrows(ResponseStatusException.class,
                () -> controller.override("activity", "openCost",
                        new GmConfigParamRequest("180", "救火", null), anonymous));
        assertEquals(403, anonymousError.getStatusCode().value());

        ResponseStatusException missingError = assertThrows(ResponseStatusException.class,
                () -> controller.override("activity", "openCost",
                        new GmConfigParamRequest("180", "救火", null), null));
        assertEquals(403, missingError.getStatusCode().value());

        assertEquals(0, params.overrideCalls, "没有操作员就不该写任何东西");
    }

    @Test
    void missingBodyIsBadRequest() {
        ResponseStatusException error = assertThrows(ResponseStatusException.class,
                () -> controller("activity.openCost").override("activity", "openCost", null, alice()));

        assertEquals(400, error.getStatusCode().value());
        assertEquals(0, params.overrideCalls);
    }

    @Test
    void whitelistRejectionMapsTo403() {
        ResponseEntity<Map<String, String>> response = controller()
                .notAllowed(new HotfixNotAllowedException("activity.openCost", List.of("activity.dropRate")));

        assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
        assertEquals("HOTFIX_NOT_ALLOWED", response.getBody().get("reason"),
                "原因码让页面能区分「不该改」与「填错了」");
        assertTrue(response.getBody().get("message").contains("activity.dropRate"));
    }

    @Test
    void nothingToRevokeMapsTo404() {
        ResponseEntity<Map<String, String>> response =
                controller().nothingToRevoke(new NoActiveOverrideException("activity.openCost"));

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertEquals("NO_ACTIVE_OVERRIDE", response.getBody().get("reason"));
    }

    @Test
    void illegalArgumentMapsTo400() {
        ResponseEntity<Map<String, String>> response =
                controller().badRequest(new IllegalArgumentException("到期时刻必须晚于当前时刻"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("BAD_REQUEST", response.getBody().get("reason"));
    }

    @Test
    void listReturnsEverythingForViewer() {
        List<GmConfigParamView> views = controller("activity.openCost").list(null);

        assertEquals(1, views.size());
        assertEquals("200", views.get(0).effectiveValue());
        assertTrue(views.get(0).hotfixAllowed());
    }
}
