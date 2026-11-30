package com.zyd.game.gm.audit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;

import jakarta.servlet.FilterChain;

/**
 * 审计过滤器的行为：记什么、记成什么样、什么时候不记、写失败时怎么办。
 *
 * <p><b>为什么用假存储而不是真库</b>：这些断言与数据库无关，而真库用例在没有 MySQL 的
 * 机器上必须跳过 —— 跳过意味着 CI 上这类行为根本没人验。真库只用来验 SQL
 * （见 {@code JdbcAuditStoreTest}）。
 */
class AuditFilterTest {

    private final CapturingStore store = new CapturingStore();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void recordsAuthorizedRequestWithOperator() throws Exception {
        authenticateAs("ops");

        execute(filter(), request("/api/gm/info", "?token=abc"), 200);

        AuditEntry entry = store.single();
        assertEquals("ops", entry.operator());
        assertEquals("/api/gm/info", entry.path(), "路径不能带查询串（查询串可能含 token）");
        assertEquals(AuditOutcome.OK, entry.outcome());
        assertEquals(200, entry.status());
        assertTrue(entry.durationMs() >= 0, "耗时不能是负数");
        assertTrue(entry.occurredAtMs() > 0, "必须有结束时刻");
    }

    @Test
    void recordsUnauthenticatedRequestAsAnonymous() throws Exception {
        // 没有认证信息 = 口令缺失或错误。这是「爆破」信号，必须记。
        execute(filter(), request("/api/gm/info", null), 401);

        AuditEntry entry = store.single();
        assertEquals(AuditEntry.ANONYMOUS, entry.operator());
        assertEquals(AuditOutcome.UNAUTHENTICATED, entry.outcome());
    }

    @Test
    void recordsAnonymousTokenAsAnonymousOperator() throws Exception {
        // 框架会给未登录请求塞一个 AnonymousAuthenticationToken，它的 isAuthenticated() 也是 true。
        // 不单独判断就会凭空多出一个叫 anonymousUser 的操作员。
        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "key", "anonymousUser", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));

        execute(filter(), request("/api/gm/info", null), 403);

        assertEquals(AuditEntry.ANONYMOUS, store.single().operator());
    }

    @Test
    void recordsForbiddenRequestWithOperator() throws Exception {
        // 已认证但没角色：这是「越权试探」信号，要能看出是谁在试。
        authenticateAs("norole");

        execute(filter(), request("/internal/whatever", null), 403);

        AuditEntry entry = store.single();
        assertEquals("norole", entry.operator());
        assertEquals(AuditOutcome.FORBIDDEN, entry.outcome());
    }

    @Test
    void skipsHealthProbe() throws Exception {
        execute(filter(), request("/actuator/health", null), 200);

        assertTrue(store.entries.isEmpty(),
                "健康探针由部署系统高频调用，记进去会把真正的信号淹掉");
    }

    @Test
    void skipsStaticAssetsButNotThePageItself() throws Exception {
        // 加了界面之后：每次刷新都会请求 JS/CSS，它们不携带「谁做了什么」；
        // 而 / 代表「有人打开了管理端」，是唯一能看出谁在用后台的信号，必须留下。
        execute(filter(), request("/assets/index-abc.js", null), 200);
        execute(filter(), request("/assets/index-abc.css", null), 200);
        execute(filter(), request("/favicon.ico", null), 200);

        assertTrue(store.entries.isEmpty(), "静态资源不该进审计：" + store.entries.size());

        execute(filter(), request("/", null), 200);

        assertEquals(1, store.entries.size(), "打开页面本身要记一条");
        assertEquals("/", store.entries.get(0).path());
    }

    @Test
    void auditFailureDoesNotChangeResponse() throws Exception {
        authenticateAs("ops");
        AuditFilter broken = new AuditFilter(entry -> {
            throw new IllegalStateException("库挂了");
        }, List.of());

        MockHttpServletResponse response = execute(broken, request("/api/gm/info", null), 200);

        assertEquals(200, response.getStatus(),
                "审计写失败不能改变已经产生的响应：故障时更要知道自己连的是哪个构建");
    }

    @Test
    void exceptionAcrossChainIsRecordedAsServerError() {
        authenticateAs("ops");
        IllegalStateException boom = new IllegalStateException("故意炸");

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> execute(filter(), request("/api/gm/info", null), 0, (req, res) -> {
                    throw boom;
                }));

        assertSame(boom, thrown, "异常必须原样往上抛，否则容器会把 500 变成正常返回");
        AuditEntry entry = store.single();
        assertEquals(AuditOutcome.SERVER_ERROR, entry.outcome());
        assertEquals(500, entry.status(),
                "异常路径上 response 里还是 200，必须按 500 记，否则审计表会出现「200 但 SERVER_ERROR」");
        assertNotNull(entry.detail());
        assertTrue(entry.detail().contains("故意炸"), "detail 要能定位原因，实际：" + entry.detail());
    }

    @Test
    void classifiesStatusCodes() {
        assertEquals(AuditOutcome.OK, AuditOutcome.classify(200));
        assertEquals(AuditOutcome.OK, AuditOutcome.classify(304));
        assertEquals(AuditOutcome.UNAUTHENTICATED, AuditOutcome.classify(401));
        assertEquals(AuditOutcome.FORBIDDEN, AuditOutcome.classify(403));
        assertEquals(AuditOutcome.CLIENT_ERROR, AuditOutcome.classify(404));
        assertEquals(AuditOutcome.CLIENT_ERROR, AuditOutcome.classify(422));
        assertEquals(AuditOutcome.SERVER_ERROR, AuditOutcome.classify(500));
        assertEquals(AuditOutcome.UNKNOWN, AuditOutcome.classify(0));
    }

    @Test
    void truncatesOverlongFieldsInsteadOfFailingTheInsert() {
        // 失败路径上的堆栈摘要很容易超长；在构造期截断，而不是让驱动层报「数据过长」，
        // 否则恰好是最需要审计的时刻丢记录。
        AuditEntry entry = new AuditEntry(1L, "x".repeat(500), "GET", "/p", 500,
                AuditOutcome.SERVER_ERROR, 1, "1.1.1.1", "u".repeat(500), "d".repeat(2000));

        assertEquals(AuditEntry.MAX_OPERATOR, entry.operator().length());
        assertEquals(AuditEntry.MAX_USER_AGENT, entry.userAgent().length());
        assertEquals(AuditEntry.MAX_DETAIL, entry.detail().length());
    }

    @Test
    void keepsNullDetailForSuccessfulRequests() throws Exception {
        authenticateAs("ops");

        execute(filter(), request("/api/gm/info", null), 200);

        assertNull(store.single().detail(), "成功请求不写 detail，避免把无意义内容灌进审计表");
    }

    private AuditFilter filter() {
        return new AuditFilter(store, GmAuditProperties.DEFAULT_SKIP_PATHS);
    }

    private static MockHttpServletRequest request(String uri, String queryString) {
        // 把查询串真正拼进 URI，才能证明「记录里不带查询串」不是靠运气。
        String fullUri = queryString == null ? uri : uri + queryString;
        MockHttpServletRequest request = new MockHttpServletRequest("GET", fullUri);
        request.setRemoteAddr("10.0.0.9");
        request.addHeader("User-Agent", "junit");
        return request;
    }

    private static void authenticateAs(String username) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                username, "n/a", AuthorityUtils.createAuthorityList("ROLE_GM_VIEWER")));
    }

    private static MockHttpServletResponse execute(AuditFilter filter, MockHttpServletRequest request,
                                                   int status) throws Exception {
        return execute(filter, request, status, (req, res) -> { });
    }

    private static MockHttpServletResponse execute(AuditFilter filter, MockHttpServletRequest request,
                                                   int status, FilterChain body) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        FilterChain chain = (req, res) -> {
            body.doFilter(req, res);
            ((MockHttpServletResponse) res).setStatus(status);
        };
        filter.doFilter(request, response, chain);
        return response;
    }

    private static final class CapturingStore implements AuditStore {
        private final List<AuditEntry> entries = new ArrayList<>();

        @Override
        public void append(AuditEntry entry) {
            entries.add(entry);
        }

        private AuditEntry single() {
            assertEquals(1, entries.size(), "期望恰好一条审计记录，实际 " + entries.size() + " 条");
            return entries.get(0);
        }
    }
}
