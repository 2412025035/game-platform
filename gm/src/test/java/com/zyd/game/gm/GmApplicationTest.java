package com.zyd.game.gm;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GM 的 HTTP 面与认证面验收。
 *
 * <p><b>为什么用真端口 + HttpClient 而不是 MockMvc</b>：Spring Boot 4.2 的
 * {@code spring-boot-test-autoconfigure:4.2.0} 里只剩 {@code jdbc} 与 {@code json} 两个包，
 * {@code @AutoConfigureMockMvc} 不再随 starter-test 出现。走真 TCP 同时验证了
 * 端口绑定、MVC 映射、Jackson 序列化（Boot 4 用 Jackson 3）与 Security 过滤器链 ——
 * 这四条里任何一条坏了，页面/脚本都会以「接口没反应」的形式失败。
 *
 * <p><b>认证面重点测拒绝路径</b>：能登录只是必要条件。这里逐条断言
 * 「不带凭据 401」「有身份但没角色 403」「登录了但访问未登记路径 403」。
 * 权限体系的失效通常不是「该进的进不来」，而是「不该进的进来了」。
 *
 * <p>凭据由 {@link #credentials} 生成，不落盘：bcrypt 摘要带随机盐，
 * 写死一份就会在用例里留下可复用的材料。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GmApplicationTest {

    private static final String VIEWER_USER = "viewer";
    private static final String VIEWER_PASSWORD = "viewer-pass";

    /** 有身份但没有只读角色：用来证明「登录成功」不等于「能看数据」。 */
    private static final String NOROLE_USER = "norole";
    private static final String NOROLE_PASSWORD = "norole-pass";

    /** 有写角色（同时给只读角色，运维一般两样都要）：用来证明「只读不能发东西」。 */
    private static final String OPERATOR_USER = "ops";
    private static final String OPERATOR_PASSWORD = "ops-pass";

    /** 测试里登记的前端来源（真实部署时是 gm-web 的静态托管地址）。 */
    private static final String ALLOWED_ORIGIN = "http://127.0.0.1:5173";

    private static final PasswordEncoder ENCODER = PasswordEncoderFactories.createDelegatingPasswordEncoder();

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void credentials(DynamicPropertyRegistry registry) {
        registry.add("gm.security.operators[0].username", () -> VIEWER_USER);
        registry.add("gm.security.operators[0].password", () -> ENCODER.encode(VIEWER_PASSWORD));
        registry.add("gm.security.operators[0].roles[0]", () -> "GM_VIEWER");
        // 模块自带的默认操作员（application.yml 的 index 0，admin）有 GM_VIEWER + GM_OPERATOR
        // 两个角色。这里把它改造成测试用的 viewer，并把第二个角色也覆盖成 GM_VIEWER，
        // 否则 viewer 会继承默认操作员的 GM_OPERATOR，「只读不能发放」那条就测不出来了。
        registry.add("gm.security.operators[0].roles[1]", () -> "GM_VIEWER");
        registry.add("gm.security.operators[1].username", () -> NOROLE_USER);
        registry.add("gm.security.operators[1].password", () -> ENCODER.encode(NOROLE_PASSWORD));
        registry.add("gm.security.operators[1].roles[0]", () -> "NOT_A_REAL_ROLE");
        registry.add("gm.security.operators[2].username", () -> OPERATOR_USER);
        registry.add("gm.security.operators[2].password", () -> ENCODER.encode(OPERATOR_PASSWORD));
        registry.add("gm.security.operators[2].roles[0]", () -> "GM_VIEWER");
        registry.add("gm.security.operators[2].roles[1]", () -> "GM_OPERATOR");
        // 前端独立部署后必须显式列出来源。这里放一个假的开发地址，
        // 用来验证「预检放行 + 允许带凭据 + 未登记来源被拒」三条 CORS 行为。
        registry.add("gm.security.cors.allowed-origins[0]", () -> ALLOWED_ORIGIN);
        // 本类验的是认证与路由，不验审计落库：审计默认开启且缺库就拒绝启动，
        // 若在这里开起来，整类用例就会依赖一台 MySQL。审计的行为由 AuditFilterTest 覆盖，
        // SQL 由 JdbcAuditStoreTest 覆盖，端到端由 platform-results 里的真进程记录覆盖。
        registry.add("gm.audit.enabled", () -> "false");
    }

    @Test
    void healthIsReachableWithoutCredentials() throws Exception {
        // 部署侧要在没有口令的环境里判断进程活没活。这条放行是刻意的，不是漏配。
        Response response = get("/actuator/health", null, null);

        assertStatus(200, response, "/actuator/health 必须免认证");
        assertContains(response.body, "\"status\":\"UP\"", "健康状态");
    }

    @Test
    void infoRequiresAuthentication() throws Exception {
        assertStatus(401, get("/api/gm/info", null, null), "不带凭据");
    }

    @Test
    void infoRejectsWrongPassword() throws Exception {
        assertStatus(401, get("/api/gm/info", VIEWER_USER, "wrong-pass"), "口令错误");
    }

    @Test
    void infoRejectsOperatorWithoutViewerRole() throws Exception {
        // 认证通过但授权不足时是 403 而不是 401：若这里是 401，浏览器会一直弹口令框，
        // 运维会以为口令错了，实际是角色没配。
        assertStatus(403, get("/api/gm/info", NOROLE_USER, NOROLE_PASSWORD), "没有 GM_VIEWER 角色");
    }

    @Test
    void servesGmInfoToViewer() throws Exception {
        Response response = get("/api/gm/info", VIEWER_USER, VIEWER_PASSWORD);

        assertStatus(200, response, "只读角色访问 /api/gm/info");
        assertContains(response.body, "\"name\":\"gm\"", "应用名");
        assertContains(response.body, "\"version\":\"1.0.0\"", "构建版本（由 Maven 资源过滤注入）");
        assertContains(response.body, "\"jdk\":\"25", "JDK 版本必须是 25");
        assertContains(response.body, "\"springVersion\":\"7.", "Spring Framework 必须是 7.x");
        assertContains(response.body, "\"slf4jVersion\":\"2.", "SLF4J 必须是 2.x");
    }

    @Test
    void unknownApiPathIsAuthorizedThenNotFound() throws Exception {
        // /api/** 由角色规则放行，所以「接口不存在」表现为 404 而不是 403。
        // 这条断言把两件事分开：授权看的是路径前缀，接口存不存在是 MVC 的事。
        assertStatus(404, get("/api/gm/not-registered", VIEWER_USER, VIEWER_PASSWORD), "未实现的接口");
    }

    @Test
    void backendNoLongerServesTheConsolePage() throws Exception {
        // 前端拆成独立部署件（gm-web）之后，本进程只有 /api 与健康探针。
        // / 不再是「页面外壳」，也不该被隐式放行：它落到 anyRequest().denyAll() → 403
        // （授权先于「有没有这个处理器」）。这条同时守住「不要把静态托管又塞回后端」。
        assertStatus(403, get("/", VIEWER_USER, VIEWER_PASSWORD), "后端不再托管页面");
    }

    @Test
    void corsPreflightAllowsConfiguredOrigin() throws Exception {
        // 前端跨域发 Basic 凭据会先发预检（Authorization 是非简单头）。
        // 预检必须 200 且回显具体来源 —— 回 * 在「允许凭据」下是无效的。
        Response response = preflight("/api/gm/info", ALLOWED_ORIGIN);

        assertStatus(200, response, "跨域预检");
        assertEquals(ALLOWED_ORIGIN, response.header("Access-Control-Allow-Origin"), "预检要回显来源");
        assertEquals("true", response.header("Access-Control-Allow-Credentials"), "预检要允许凭据");
    }

    @Test
    void corsActualRequestCarriesAllowOrigin() throws Exception {
        Response response = get("/api/gm/info", VIEWER_USER, VIEWER_PASSWORD, ALLOWED_ORIGIN);

        assertStatus(200, response, "已登记来源的跨域请求");
        assertEquals(ALLOWED_ORIGIN, response.header("Access-Control-Allow-Origin"), "实际请求也要回显来源");
    }

    @Test
    void corsRejectsUnconfiguredOrigin() throws Exception {
        // 没登记的来源一律拒绝：管理端的跨域放行必须是显式动作，不能靠「默认放行」。
        Response response = get("/api/gm/info", VIEWER_USER, VIEWER_PASSWORD, "http://evil.example");

        assertStatus(403, response, "未登记来源的跨域请求");
    }

    @Test
    void unregisteredPathOutsideApiIsDenied() throws Exception {
        // anyRequest().denyAll() 的作用在这里体现：新增能力必须显式登记路径与角色，
        // 否则哪怕带着合法凭据也进不去。这条同时守住「不要为了省事把默认改成 authenticated()」。
        assertStatus(403, get("/internal/whatever", VIEWER_USER, VIEWER_PASSWORD), "未登记路径");
    }

    @Test
    void auditQueryDoesNotExistWhenAuditIsDisabled() throws Exception {
        // 本类刻意关掉审计（见 credentials 的注释）。此时既没有审计库也没有查询接口，
        // 访问得到 404 —— 意思是「这个部署没开审计」，不是「接口写错了」。
        // 这条同时守住「审计开关必须同时作用于写入与查询」，否则会出现一张永远为空的表。
        assertStatus(404, get("/api/gm/audit", VIEWER_USER, VIEWER_PASSWORD), "审计关闭时的查询接口");
    }

    @Test
    void mailEndpointsDoNotExistWhenMailIsDisabled() throws Exception {
        // 邮件默认关闭（gm.mail.enabled=false）。此时路径不存在 → 404，意思是
        // 「这个部署没开邮件」，而不是「接口写错了」。这条守住「关着就不能静默收下请求」：
        // 若接口在、只是不写库，GM 页面会显示「已发送」而玩家永远收不到。
        assertStatus(404, get("/api/gm/mails?userId=1", VIEWER_USER, VIEWER_PASSWORD), "邮件关闭时的查询");
        assertStatus(404, post("/api/gm/mails", OPERATOR_USER, OPERATOR_PASSWORD,
                "{\"userId\":1,\"type\":\"COMPENSATION\",\"title\":\"t\",\"reason\":\"COMPENSATION\","
                        + "\"attachments\":[{\"type\":\"currency\",\"defineId\":1,\"amount\":1}]}"),
                "邮件关闭时的发送");
    }

    @Test
    void itemQueryRequiresAuthentication() throws Exception {
        assertStatus(401, get("/api/gm/users/7/items", null, null), "物品查询不带凭据");
    }

    @Test
    void itemQueryReportsNotConfiguredInsteadOfEmptyBag() throws Exception {
        // 本类没有配 gm.item.peer（单测不起游戏服）。此时必须回 503 + 原因码，
        // 不能回 {"rows":[]} —— 空列表在业务上表示「这个玩家没有物品」。
        Response response = get("/api/gm/users/7/items", VIEWER_USER, VIEWER_PASSWORD);

        assertStatus(503, response, "未配置对端时的物品查询");
        assertContains(response.body, "ITEM_PEER_NOT_CONFIGURED", "原因码");
    }

    @Test
    void newMailWriteEndpointsAreNotOpenToReadOnlyOperators() throws Exception {
        // 即使邮件功能关闭，授权也必须先于 404：否则开启后只读角色会直接获得写权限。
        for (String path : List.of("/api/gm/mails/direct", "/api/gm/mails/broadcasts",
                "/api/gm/mails/broadcasts/1/terminate")) {
            assertStatus(403, post(path, VIEWER_USER, VIEWER_PASSWORD, "{}"),
                    "只有 GM_VIEWER 不能写 " + path);
        }
    }

    @Test
    void grantIsNotOpenToReadOnlyOperators() throws Exception {
        // 「只读角色」如果也能发东西，这个名字就名不副实，审计里也分不出谁能改资产。
        assertStatus(401, post("/api/gm/item-commands", null, null, grantBody()), "发放不带凭据");
        assertStatus(403, post("/api/gm/item-commands", VIEWER_USER, VIEWER_PASSWORD, grantBody()),
                "只有 GM_VIEWER 不能发放");
        assertStatus(403, post("/api/gm/item-commands/whatever/retry", VIEWER_USER, VIEWER_PASSWORD, ""),
                "只有 GM_VIEWER 不能重试");
    }

    @Test
    void grantWithOperatorRoleReportsMissingStoreInsteadOfPretending() throws Exception {
        // 本类关掉了审计（因此没有管理库）：受理意图无处落盘时必须回 503，
        // 而不是「受理成功」—— 后者会让一笔资产变更没有任何记录。
        Response response = post("/api/gm/item-commands", OPERATOR_USER, OPERATOR_PASSWORD, grantBody());

        assertStatus(503, response, "没有管理库时的发放");
        assertContains(response.body, "ITEM_COMMAND_STORE_NOT_CONFIGURED", "原因码");
    }

    private static String grantBody() {
        return "{\"userId\":7,\"reason\":\"GM_GRANT\","
                + "\"items\":[{\"type\":\"currency\",\"defineId\":1,\"amount\":500}]}";
    }

    @Test
    void configParamsDoNotExistWhenDisabled() throws Exception {
        // 本类没有配 gm.params.*（默认 enabled=false）。此时控制器不注册，访问得到 404 ——
        // 意思是「这个部署没开参数管理」，不是路径写错。
        // 这条守住「开关必须同时作用于装配与路由」：只关装配不关路由会得到一个 500。
        assertStatus(404, get("/api/gm/config-params", VIEWER_USER, VIEWER_PASSWORD), "参数管理关闭时的接口");
    }

    @Test
    void configParamWritesAreNotOpenToReadOnlyOperators() throws Exception {
        // 读与写必须分成两个角色：只读角色能改参数，「只读」这个名字就名不副实。
        // 这里断言的是**安全链规则**，与功能是否启用无关 —— 规则先于 MVC 生效，
        // 所以即使接口没注册，只读角色也会在授权阶段被拒（403 而不是 404）。
        assertStatus(401, put("/api/gm/config-params/activity/openCost", null, null, paramBody()),
                "改参数不带凭据");
        assertStatus(403, put("/api/gm/config-params/activity/openCost", VIEWER_USER, VIEWER_PASSWORD,
                paramBody()), "只有 GM_VIEWER 不能改参数");
        assertStatus(403, delete("/api/gm/config-params/activity/openCost", VIEWER_USER, VIEWER_PASSWORD),
                "只有 GM_VIEWER 不能撤销覆盖");
        // 一键发布同理：它写 base（永久生效），只读角色必须挡在授权阶段（与功能开关无关）。
        assertStatus(403, post("/api/gm/config-params/publish", VIEWER_USER, VIEWER_PASSWORD, ""),
                "只有 GM_VIEWER 不能一键发布参数");
    }

    @Test
    void paramPublishDoesNotExistWhenDisabled() throws Exception {
        // 与参数管理同样的口径：两个开关默认都是 false，接口不存在 → 404。
        assertStatus(404, post("/api/gm/config-params/publish", OPERATOR_USER, OPERATOR_PASSWORD, ""),
                "一键发布关闭时的接口");
    }

    private static String paramBody() {
        return "{\"value\":\"180\",\"reason\":\"救火\"}";
    }

    private Response get(String path, String user, String password) throws Exception {
        return get(path, user, password, null);
    }

    private Response get(String path, String user, String password, String origin) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .GET();
        if (origin != null) {
            builder.header("Origin", origin);
        }
        return send(builder, user, password);
    }

    private Response preflight(String path, String origin) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Origin", origin)
                .header("Access-Control-Request-Method", "GET")
                .header("Access-Control-Request-Headers", "authorization")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody());
        return send(builder, null, null);
    }

    private Response post(String path, String user, String password, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        return send(builder, user, password);
    }

    private Response put(String path, String user, String password, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        return send(builder, user, password);
    }

    private Response delete(String path, String user, String password) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10))
                .DELETE();
        return send(builder, user, password);
    }

    private static Response send(HttpRequest.Builder builder, String user, String password) throws Exception {
        if (user != null) {
            String raw = user + ":" + password;
            builder.header("Authorization", "Basic "
                    + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8)));
        }
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(), response.body(),
                response.headers().firstValue("Content-Type").orElse(""), response.headers().map());
    }

    private record Response(int status, String body, String contentType, Map<String, List<String>> headers) {

        String header(String name) {
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(name)) {
                    return entry.getValue().isEmpty() ? null : entry.getValue().get(0);
                }
            }
            return null;
        }
    }

    private static void assertStatus(int expected, Response response, String what) {
        if (expected != response.status) {
            throw new AssertionError(what + "：期望 " + expected + "，实际 " + response.status
                    + "，body=" + response.body);
        }
    }

    private static void assertContains(String body, String expected, String what) {
        if (!body.contains(expected)) {
            throw new AssertionError(what + " 期望包含 " + expected + "，实际 body=" + body);
        }
    }
}
