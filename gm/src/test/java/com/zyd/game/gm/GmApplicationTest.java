package com.zyd.game.gm;

import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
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
 * 「不带凭据 401」「有身份但没角色 403」「登录了但访问未登记路径 403」
 * 「有会话但缺 CSRF 令牌的写请求 403」。
 * 权限体系的失效通常不是「该进的进不来」，而是「不该进的进来了」。
 *
 * <p><b>会话怎么来</b>：认证走表单登录，凭据由 {@link #credentials} 生成、不落盘：
 * bcrypt 摘要带随机盐，写死一份就会在用例里留下可复用的材料。
 * 每个 {@link Session} 自带一个 cookie 管理器，登录一次后复用 JSESSIONID；
 * 写请求的 CSRF 令牌从 {@code XSRF-TOKEN} cookie 读出后放进请求头。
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

    private static final String CSRF_COOKIE = "XSRF-TOKEN";
    private static final String CSRF_HEADER = "X-XSRF-TOKEN";

    private static final PasswordEncoder ENCODER = PasswordEncoderFactories.createDelegatingPasswordEncoder();

    /** 同一个用户只登录一次：bcrypt 每次约百毫秒，逐请求登录会让整类用例变得很慢。 */
    private final Map<String, Session> sessions = new HashMap<>();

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
        Response response = execute(request("GET", "/actuator/health", null, null, null, null), null);

        assertStatus(200, response, "/actuator/health 必须免认证");
        assertContains(response.body, "\"status\":\"UP\"", "健康状态");
    }

    @Test
    void infoRequiresAuthentication() throws Exception {
        assertStatus(401, execute(request("GET", "/api/gm/info", null, null, null, null), null),
                "不带凭据");
    }

    @Test
    void loginRejectsWrongPassword() throws Exception {
        // 口令错误在登录入口就被拒（401），不会进入 /api/gm/info。
        Session fresh = new Session();
        Response response = login(fresh, VIEWER_USER, "wrong-pass");
        assertStatus(401, response, "口令错误");
        assertContains(response.body, "UNAUTHENTICATED", "失败原因码");
    }

    @Test
    void infoRejectsOperatorWithoutViewerRole() throws Exception {
        // 认证通过但授权不足时是 403 而不是 401：401 会让前端反复弹登录页，
        // 运维会以为口令错了，实际是角色没配。
        Session session = session(NOROLE_USER, NOROLE_PASSWORD);
        assertStatus(403, get("/api/gm/info", session), "没有 GM_VIEWER 角色");
    }

    @Test
    void servesGmInfoToViewer() throws Exception {
        Response response = get("/api/gm/info", session(VIEWER_USER, VIEWER_PASSWORD));

        assertStatus(200, response, "只读角色访问 /api/gm/info");
        assertContains(response.body, "\"name\":\"gm\"", "应用名");
        assertContains(response.body, "\"version\":\"1.0.0\"", "构建版本（由 Maven 资源过滤注入）");
        assertContains(response.body, "\"jdk\":\"2", "JDK 版本（编译目标是 25，运行时可更新）");
        assertContains(response.body, "\"springVersion\":\"7.", "Spring Framework 必须是 7.x");
        assertContains(response.body, "\"slf4jVersion\":\"2.", "SLF4J 必须是 2.x");
        assertContains(response.body, "\"roles\":[\"ROLE_GM_VIEWER\"]", "当前会话的只读角色");
    }

    @Test
    void unknownApiPathIsAuthorizedThenNotFound() throws Exception {
        // /api/** 由角色规则放行，所以「接口不存在」表现为 404 而不是 403。
        // 这条断言把两件事分开：授权看的是路径前缀，接口存不存在是 MVC 的事。
        assertStatus(404, get("/api/gm/not-registered", session(VIEWER_USER, VIEWER_PASSWORD)),
                "未实现的接口");
    }

    @Test
    void backendNoLongerServesTheConsolePage() throws Exception {
        // 前端拆成独立部署件（gm-web）之后，本进程只有 /api 与健康探针。
        // / 不再是「页面外壳」，也不该被隐式放行：它落到 anyRequest().denyAll() → 403
        // （授权先于「有没有这个处理器」）。这条同时守住「不要把静态托管又塞回后端」。
        assertStatus(403, get("/", session(VIEWER_USER, VIEWER_PASSWORD)), "后端不再托管页面");
    }

    @Test
    void corsPreflightAllowsConfiguredOrigin() throws Exception {
        // 前端跨域请求会先发预检（Content-Type / X-XSRF-TOKEN 都是非简单头）。
        // 预检必须 200 且回显具体来源 —— 回 * 在「允许凭据」下是无效的。
        HttpRequest.Builder builder = base("OPTIONS", "/api/gm/info")
                .header("Origin", ALLOWED_ORIGIN)
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "content-type,x-xsrf-token")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody());
        Response response = execute(builder, null);

        assertStatus(200, response, "跨域预检");
        assertEquals(ALLOWED_ORIGIN, response.header("Access-Control-Allow-Origin"), "预检要回显来源");
        assertEquals("true", response.header("Access-Control-Allow-Credentials"), "预检要允许凭据");
    }

    @Test
    void corsActualRequestCarriesAllowOrigin() throws Exception {
        HttpRequest.Builder builder = request("GET", "/api/gm/info", null, session(VIEWER_USER, VIEWER_PASSWORD),
                null, null).header("Origin", ALLOWED_ORIGIN);
        Response response = execute(builder, session(VIEWER_USER, VIEWER_PASSWORD));

        assertStatus(200, response, "已登记来源的跨域请求");
        assertEquals(ALLOWED_ORIGIN, response.header("Access-Control-Allow-Origin"), "实际请求也要回显来源");
    }

    @Test
    void corsRejectsUnconfiguredOrigin() throws Exception {
        // 没登记的来源一律拒绝：管理端的跨域放行必须是显式动作，不能靠「默认放行」。
        Session session = session(VIEWER_USER, VIEWER_PASSWORD);
        HttpRequest.Builder builder = request("GET", "/api/gm/info", null, session, null, null)
                .header("Origin", "http://evil.example");
        Response response = execute(builder, session);

        assertStatus(403, response, "未登记来源的跨域请求");
    }

    @Test
    void unregisteredPathOutsideApiIsDenied() throws Exception {
        // anyRequest().denyAll() 的作用在这里体现：新增能力必须显式登记路径与角色，
        // 否则哪怕带着合法会话也进不去。这条同时守住「不要为了省事把默认改成 authenticated()」。
        assertStatus(403, get("/internal/whatever", session(VIEWER_USER, VIEWER_PASSWORD)), "未登记路径");
    }

    @Test
    void auditQueryDoesNotExistWhenAuditIsDisabled() throws Exception {
        // 本类刻意关掉审计（见 credentials 的注释）。此时既没有审计库也没有查询接口，
        // 访问得到 404 —— 意思是「这个部署没开审计」，不是「接口写错了」。
        // 这条同时守住「审计开关必须同时作用于写入与查询」，否则会出现一张永远为空的表。
        assertStatus(404, get("/api/gm/audit", session(VIEWER_USER, VIEWER_PASSWORD)), "审计关闭时的查询接口");
    }

    @Test
    void mailEndpointsDoNotExistWhenMailIsDisabled() throws Exception {
        // 邮件默认关闭（gm.mail.enabled=false）。此时路径不存在 → 404，意思是
        // 「这个部署没开邮件」，而不是「接口写错了」。这条守住「关着就不能静默收下请求」：
        // 若接口在、只是不写库，GM 页面会显示「已发送」而玩家永远收不到。
        assertStatus(404, get("/api/gm/mails?userId=1", session(VIEWER_USER, VIEWER_PASSWORD)), "邮件关闭时的查询");
        assertStatus(404, post("/api/gm/mails", session(OPERATOR_USER, OPERATOR_PASSWORD),
                "{\"userId\":1,\"type\":\"COMPENSATION\",\"title\":\"t\",\"reason\":\"COMPENSATION\","
                        + "\"attachments\":[{\"type\":\"currency\",\"defineId\":1,\"amount\":1}]}"),
                "邮件关闭时的发送");
    }

    @Test
    void itemQueryRequiresAuthentication() throws Exception {
        assertStatus(401, execute(request("GET", "/api/gm/users/7/items", null, null, null, null), null),
                "物品查询不带凭据");
    }

    @Test
    void itemQueryReportsNotConfiguredInsteadOfEmptyBag() throws Exception {
        // 本类没有配 gm.item.peer（单测不起游戏服）。此时必须回 503 + 原因码，
        // 不能回 {"rows":[]} —— 空列表在业务上表示「这个玩家没有物品」。
        Response response = get("/api/gm/users/7/items", session(VIEWER_USER, VIEWER_PASSWORD));

        assertStatus(503, response, "未配置对端时的物品查询");
        assertContains(response.body, "ITEM_PEER_NOT_CONFIGURED", "原因码");
    }

    @Test
    void newMailWriteEndpointsAreNotOpenToReadOnlyOperators() throws Exception {
        // 即使邮件功能关闭，授权也必须先于 404：否则开启后只读角色会直接获得写权限。
        Session viewer = session(VIEWER_USER, VIEWER_PASSWORD);
        for (String path : List.of("/api/gm/mails/direct", "/api/gm/mails/broadcasts",
                "/api/gm/mails/broadcasts/1/terminate")) {
            assertStatus(403, post(path, viewer, "{}"), "只有 GM_VIEWER 不能写 " + path);
        }
    }

    @Test
    void grantIsNotOpenToReadOnlyOperators() throws Exception {
        // 「只读角色」如果也能发东西，这个名字就名不副实，审计里也分不出谁能改资产。
        assertStatus(401, post("/api/gm/item-commands", null, grantBody()), "发放不带凭据");
        Session viewer = session(VIEWER_USER, VIEWER_PASSWORD);
        assertStatus(403, post("/api/gm/item-commands", viewer, grantBody()), "只有 GM_VIEWER 不能发放");
        assertStatus(403, post("/api/gm/item-commands/preview", viewer, grantBody()),
                "只有 GM_VIEWER 不能预览发放");
        assertStatus(403, post("/api/gm/item-commands/whatever/confirm", viewer,
                "{\"previewDigest\":\"" + "0".repeat(64) + "\"}"), "只有 GM_VIEWER 不能确认发放");
        assertStatus(403, post("/api/gm/item-commands/whatever/retry", viewer, ""), "只有 GM_VIEWER 不能重试");
    }

    @Test
    void directGrantIsRejectedAndPreviewRequiresConfiguredOwner() throws Exception {
        Session operator = session(OPERATOR_USER, OPERATOR_PASSWORD);
        Response direct = post("/api/gm/item-commands", operator, grantBody());

        assertStatus(409, direct, "旧直接提交入口必须要求预览确认");
        assertContains(direct.body, "PREVIEW_REQUIRED", "原因码");

        Response preview = post("/api/gm/item-commands/preview", operator, grantBody());
        assertStatus(503, preview, "未配置所有者时不能生成本地假预览");
        assertContains(preview.body, "ITEM_PEER_NOT_CONFIGURED", "原因码");
    }

    @Test
    void writeWithoutCsrfTokenIsRejected() throws Exception {
        // 会话 cookie 会被浏览器自动携带，所以写请求必须另有 CSRF 令牌：
        // 否则任何站点都能借操作员的 cookie 发一笔物品。
        Session operator = session(OPERATOR_USER, OPERATOR_PASSWORD);
        HttpRequest.Builder builder = base("POST", "/api/gm/item-commands")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(grantBody()));
        Response response = execute(builder, operator);

        assertStatus(403, response, "有会话但缺 CSRF 令牌的写请求");
    }

    @Test
    void writeWithWrongCsrfTokenIsRejected() throws Exception {
        Session operator = session(OPERATOR_USER, OPERATOR_PASSWORD);
        HttpRequest.Builder builder = base("POST", "/api/gm/item-commands")
                .header("Content-Type", "application/json")
                .header(CSRF_HEADER, "not-the-real-token")
                .POST(HttpRequest.BodyPublishers.ofString(grantBody()));
        Response response = execute(builder, operator);

        assertStatus(403, response, "CSRF 令牌错误的写请求");
    }

    @Test
    void logoutInvalidatesSession() throws Exception {
        Session operator = session(OPERATOR_USER, OPERATOR_PASSWORD);
        assertStatus(200, get("/api/gm/info", operator), "登出前可访问");

        assertStatus(200, post("/api/gm/logout", operator, ""), "登出");

        // 登出后同一个 cookie 不再被认可（会话已失效并删除 cookie）。
        assertStatus(401, get("/api/gm/info", operator), "登出后");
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
        assertStatus(404, get("/api/gm/config-params", session(VIEWER_USER, VIEWER_PASSWORD)),
                "参数管理关闭时的接口");
    }

    @Test
    void configParamWritesAreNotOpenToReadOnlyOperators() throws Exception {
        // 读与写必须分成两个角色：只读角色能改参数，「只读」这个名字就名不副实。
        // 这里断言的是**安全链规则**，与功能是否启用无关 —— 规则先于 MVC 生效，
        // 所以即使接口没注册，只读角色也会在授权阶段被拒（403 而不是 404）。
        Session viewer = session(VIEWER_USER, VIEWER_PASSWORD);
        assertStatus(401, put("/api/gm/config-params/activity/openCost", null, paramBody()),
                "改参数不带凭据");
        assertStatus(403, put("/api/gm/config-params/activity/openCost", viewer,
                paramBody()), "只有 GM_VIEWER 不能改参数");
        assertStatus(403, delete("/api/gm/config-params/activity/openCost", viewer),
                "只有 GM_VIEWER 不能撤销覆盖");
        // 一键发布同理：它写 base（永久生效），只读角色必须挡在授权阶段（与功能开关无关）。
        assertStatus(403, post("/api/gm/config-params/publish", viewer, ""),
                "只有 GM_VIEWER 不能一键发布参数");
    }

    @Test
    void paramPublishDoesNotExistWhenDisabled() throws Exception {
        // 与参数管理同样的口径：两个开关默认都是 false，接口不存在 → 404。
        assertStatus(404, post("/api/gm/config-params/publish",
                        session(OPERATOR_USER, OPERATOR_PASSWORD), ""),
                "一键发布关闭时的接口");
    }

    @Test
    void assetReleasePromoteRequiresOperatorRole() throws Exception {
        // 资源发布默认关闭（gm.asset-release.enabled=false）时接口不存在，但授权先于 MVC：
        // 只读角色必须在安全链被拒（403），操作员才允许走到 404（接口未启用）。
        String body = "{\"appId\":\"doudizhu\",\"fromGroup\":\"canary-a\",\"toGroup\":\"default\","
                + "\"force\":false,\"reason\":\"放量\"}";
        assertStatus(401, post("/api/gm/asset-release/promote", null, body), "提升不带凭据");
        assertStatus(403, post("/api/gm/asset-release/promote", session(VIEWER_USER, VIEWER_PASSWORD), body),
                "只有 GM_VIEWER 不能提升资源组");
        assertStatus(404, post("/api/gm/asset-release/promote", session(OPERATOR_USER, OPERATOR_PASSWORD), body),
                "资源发布关闭时接口不存在");
    }

    @Test
    void canaryDashboardReadableByViewerAndRollbackRequiresOperator() throws Exception {
        Session viewer = session(VIEWER_USER, VIEWER_PASSWORD);
        Session operator = session(OPERATOR_USER, OPERATOR_PASSWORD);

        // 看板 GET 走只读角色；缺源（未配置登录指标/风控/资源发布）必须降级为 200 而不是 500。
        Response dashboard = get("/api/gm/canary/dashboard", viewer);
        assertStatus(200, dashboard, "只读角色看灰度看板");
        assertContains(dashboard.body, "\"loginGroups\"", "登录组字段");
        assertContains(dashboard.body, "\"clientMetrics\"", "客户端指标字段");
        assertContains(dashboard.body, "\"serverReleaseGroups\"", "服务端组占位");
        assertContains(dashboard.body, "\"rollbackActions\"", "回滚入口");

        // 回滚是写操作：未认证 401、只读 403；操作员通过安全链后因未配置回滚地址/流水返回 503。
        String body = "{\"envId\":1,\"reason\":\"回滚\"}";
        assertStatus(401, post("/api/gm/canary/rollback/login", null, body), "回滚不带凭据");
        assertStatus(403, post("/api/gm/canary/rollback/login", viewer, body),
                "只有 GM_VIEWER 不能回滚登录灰度");
        assertStatus(403, post("/api/gm/canary/rollback/asset", viewer,
                "{\"appId\":\"doudizhu\",\"fromGroup\":\"default\",\"toGroup\":\"canary-a\","
                        + "\"force\":true,\"reason\":\"回滚\"}"), "只有 GM_VIEWER 不能回滚资源组");
        assertStatus(503, post("/api/gm/canary/rollback/login", operator, body),
                "操作员通过授权后，未配置回滚流水/地址时拒绝执行");
    }

    @Test
    void releaseEndpointsRequireOperatorAndAreDisabledByDefault() throws Exception {
        // 服务端发布状态机默认关闭（gm.release.enabled=false）。授权先于 MVC：
        // 未认证 401、只读角色 403、操作员才走到 404（接口未启用）。
        String body = "{\"releaseGroup\":\"r-test\",\"previousGroup\":\"default\",\"targetUnits\":[1]}";
        assertStatus(401, post("/api/gm/release", null, body), "创建发布不带凭据");
        assertStatus(403, post("/api/gm/release", session(VIEWER_USER, VIEWER_PASSWORD), body),
                "只有 GM_VIEWER 不能创建发布");
        assertStatus(403, post("/api/gm/release/1/rollback", session(VIEWER_USER, VIEWER_PASSWORD),
                "{\"reason\":\"回滚\"}"), "只有 GM_VIEWER 不能回滚发布");
        assertStatus(403, post("/api/gm/release/1/force-handoff", session(VIEWER_USER, VIEWER_PASSWORD),
                "{\"unitId\":1,\"reason\":\"强切\",\"confirm\":true}"), "只有 GM_VIEWER 不能紧急强切");
        assertStatus(404, post("/api/gm/release", session(OPERATOR_USER, OPERATOR_PASSWORD), body),
                "发布关闭时创建接口不存在");
        assertStatus(404, get("/api/gm/release", session(VIEWER_USER, VIEWER_PASSWORD)),
                "发布关闭时列表接口不存在");
    }

    private static String paramBody() {
        return "{\"value\":\"180\",\"reason\":\"救火\"}";
    }

    // ------------------------------------------------------------------ 会话辅助

    private Session session(String user, String password) throws Exception {
        String key = user + ":" + password;
        Session cached = sessions.get(key);
        if (cached != null) {
            return cached;
        }
        Session created = new Session();
        Response response = login(created, user, password);
        if (response.status != 200) {
            throw new AssertionError("登录 " + user + " 失败：status=" + response.status + " body=" + response.body);
        }
        sessions.put(key, created);
        return created;
    }

    private Response login(Session session, String user, String password) throws Exception {
        // 先取 CSRF 令牌并种下 cookie；登录本身也是受 CSRF 保护的 POST。
        session.refreshCsrf(port);
        String form = "username=" + URLEncoder.encode(user, StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
        HttpRequest.Builder builder = base("POST", "/api/gm/login")
                .header("Content-Type", "application/x-www-form-urlencoded");
        String token = session.csrfToken();
        if (token != null) {
            builder.header(CSRF_HEADER, token);
        }
        builder.POST(HttpRequest.BodyPublishers.ofString(form));
        Response response = execute(builder, session);
        // 登录成功会轮换 CSRF 令牌（防会话固定的一部分）：旧值必须丢掉，
        // 否则登录后的第一个写请求会被 CSRF 过滤器拒成 403。
        session.invalidateCsrf();
        session.refreshCsrf(port);
        return response;
    }

    private Response get(String path, Session session) throws Exception {
        return execute(request("GET", path, null, session, null, null), session);
    }

    private Response post(String path, Session session, String body) throws Exception {
        return execute(request("POST", path, null, session, body, null), session);
    }

    private Response put(String path, Session session, String body) throws Exception {
        return execute(request("PUT", path, null, session, body, null), session);
    }

    private Response delete(String path, Session session) throws Exception {
        return execute(request("DELETE", path, null, session, null, null), session);
    }

    private HttpRequest.Builder base(String method, String path) {
        return HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
    }

    /**
     * 组装一个请求：会话决定 cookie，非 GET 自动带 CSRF 头。
     *
     * <p>cookie 由 {@link CookieManager} 管理，不手拼 {@code Cookie} 头；
     * CSRF 令牌每次从 cookie 管理器现读 —— 登录成功时框架会轮换它，
     * 缓存旧值会让登录后的第一个写请求莫名 403。
     */
    private HttpRequest.Builder request(String method, String path, String ignored, Session session,
                                       String body, String origin) {
        HttpRequest.Builder builder = base(method, path);
        if (origin != null) {
            builder.header("Origin", origin);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        if (!"GET".equals(method) && session != null) {
            String token = session.csrfToken();
            if (token != null) {
                builder.header(CSRF_HEADER, token);
            }
        }
        return switch (method) {
            case "GET" -> builder.GET();
            case "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            case "PUT" -> builder.PUT(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
            case "DELETE" -> builder.DELETE();
            default -> throw new IllegalArgumentException(method);
        };
    }

    private Response execute(HttpRequest.Builder builder, Session session) throws Exception {
        HttpClient client = session == null
                ? HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
                : session.client;
        HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(), response.body(),
                response.headers().firstValue("Content-Type").orElse(""), response.headers().map());
    }

    /** 一个独立浏览器的等价物：cookie 管理器 + 复用的 HttpClient。 */
    private static final class Session {

        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient client;

        /** 当前 CSRF 令牌；null = 尚未取得，用前先 {@link #refreshCsrf}。 */
        private String csrf;

        Session() {
            this.client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .cookieHandler(cookies)
                    .build();
        }

        String csrfToken() {
            return csrf;
        }

        /** 丢掉缓存的令牌（登录轮换后必须重取，见 {@link #login}）。 */
        void invalidateCsrf() {
            csrf = null;
        }

        /** 从 /api/gm/csrf 取当前有效令牌：服务端会在需要时重设 XSRF-TOKEN cookie。 */
        void refreshCsrf(int port) throws Exception {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + port + "/api/gm/csrf"))
                    .timeout(Duration.ofSeconds(10))
                    .GET()
                    .build();
            client.send(request, HttpResponse.BodyHandlers.ofString());
            for (HttpCookie cookie : cookies.getCookieStore().getCookies()) {
                if (CSRF_COOKIE.equals(cookie.getName())) {
                    csrf = cookie.getValue();
                }
            }
        }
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
