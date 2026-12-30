package com.zyd.game.loginserver.e2e;

import com.sun.net.httpserver.HttpServer;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.api.ApiExceptionHandler;
import com.zyd.game.loginserver.api.LoginGatewayController;
import com.zyd.game.loginserver.config.JacksonConfig;
import com.zyd.game.loginserver.env.JedisSessionRedisFactory;
import com.zyd.game.loginserver.env.LoginEnvironment;
import com.zyd.game.loginserver.env.LoginEnvironmentFactory;
import com.zyd.game.loginserver.env.LoginEnvironmentRegistry;
import com.zyd.game.loginserver.zone.PackageVisibility;
import com.zyd.game.rpc.account.AccountCalls;
import com.zyd.game.rpc.account.AccountContract;
import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.account.UserResolveContract;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.account.UserRolesContract;
import com.zyd.game.rpc.account.UserRolesReply;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.JacksonJsonHttpMessageConverter;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * <b>真实资源库 + 真实 Redis + 真实 gRPC 契约的隔离环境 E2E</b>：
 * 覆盖多环境（{@code /login/{envId}/*}）与会话逻辑库隔离、包体必填/标签过滤。
 *
 * <h2>怎么跑（默认真库/真 Redis，缺配置直接失败）</h2>
 * <ul>
 *   <li>{@code -Dplatform.db.properties=<仓库外的 properties>}：含 {@code url/user/password}，
 *       与 {@code ResourceZoneLoaderRealDbTest} 同一约定（Surefire 默认注入本机开发配置）；
 *       用例会创建并清理 {@code platform_test_login} 测试库
 *       （夹具 {@code db/test-fixtures/99-platform_test_login.fixture.sql}），<b>不碰 {@code resource}</b> 库。</li>
 *   <li>Redis 地址默认读资源库 {@code redissource}（{@code AliasName=session}，与 mainserver 的
 *       {@code RedisConfigLoader} 同一配置源）；显式 {@code -Dplatform.redis.endpoint=host:port}
 *       可覆盖（与 {@code JedisRedisNodeTest} 同一约定）。读取失败或无可用节点直接失败，不跳过。</li>
 *   <li>可选 {@code -Dlogin.e2e.redis.db1=14} / {@code db2=15}：用例专用逻辑库
 *       （<b>默认 14/15，用例会 FLUSHDB 这两个库</b>；不要指向共享业务库）。</li>
 * </ul>
 *
 * <h2>覆盖内容</h2>
 * <ol>
 *   <li>两个环境指向同一真实 Redis 实例的不同逻辑库（14/15）与同一真实资源库：
 *       环境 1 的登录票据/会话只能落在 DB 14，环境 2 落在 DB 15；同键名不串服。</li>
 *   <li>包体规则来自真实 {@code commonconfig.defaultPackageVersion=2.0} + {@code packagestateconfig}：
 *       Allowed 命中可见、Deny 拒绝、Allowed 非空未命中拒绝、Hidden 仅隐藏但可直选；
 *       {@code IsUsing=0}/未找到行 fail-open；非法/缺失 {@code packageId} 400。</li>
 *   <li>旧路径 {@code /login/*} 已移除；非法/未配置 {@code envId} 分别 400/404。</li>
 * </ol>
 */
class LoginMultiEnvRealDbAndRedisE2ETest {

    private static final String DB_PROPERTY = "platform.db.properties";
    private static final String REDIS_PROPERTY = "platform.redis.endpoint";
    private static final String FIXTURE_SCRIPT = "99-platform_test_login.fixture.sql";
    private static final String FIXTURE_DATABASE = "platform_test_login";

    private static final int RPC_PORT = 61245;
    private static final long ACCOUNT_ID = 100L;
    private static final long USER_ID = 7L;
    private static final int DEFAULT_DB_1 = 14;
    private static final int DEFAULT_DB_2 = 15;

    private static boolean configured;
    private static String resourceUrl;
    private static String dbUser;
    private static String dbPassword;
    private static String redisHost;
    private static int redisPort;
    private static int redisDb1;
    private static int redisDb2;

    private HttpServer channelStub;
    private RpcServer rpcServer;
    private LoginEnvironment env1;
    private LoginEnvironment env2;
    private MockMvc mvc;

    @BeforeAll
    static void prepareExternal() throws Exception {
        String dbPropsPath = System.getProperty(DB_PROPERTY);
        if (dbPropsPath == null || dbPropsPath.isBlank()) {
            throw new IllegalStateException("未提供 -D" + DB_PROPERTY + "，真实库 E2E 不再跳过；"
                    + "默认请通过 mvn test 运行（Surefire 会注入本机开发配置）");
        }
        if (!Files.isRegularFile(Path.of(dbPropsPath))) {
            throw new IllegalStateException("properties 文件不存在：" + dbPropsPath);
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(dbPropsPath))) {
            props.load(in);
        }
        String driver = props.getProperty("driver", "org.mariadb.jdbc.Driver");
        if (driver == null || driver.isBlank()) {
            driver = "org.mariadb.jdbc.Driver";
        }
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("JDBC 驱动不在 classpath：" + driver, e);
        }
        String baseUrl = props.getProperty("url");
        dbUser = props.getProperty("user");
        dbPassword = props.getProperty("password", "");
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalStateException("properties 缺少 url：" + dbPropsPath);
        }
        resourceUrl = withDatabase(baseUrl, FIXTURE_DATABASE);

        String redisEndpoint = System.getProperty(REDIS_PROPERTY);
        if (redisEndpoint == null || redisEndpoint.isBlank()) {
            redisEndpoint = redisEndpointFromResourceDb(baseUrl, dbUser, dbPassword);
        }
        int colon = redisEndpoint.lastIndexOf(':');
        if (colon <= 0 || colon == redisEndpoint.length() - 1) {
            throw new IllegalStateException(REDIS_PROPERTY + " 必须是 host:port：" + redisEndpoint);
        }
        redisHost = redisEndpoint.substring(0, colon).trim();
        try {
            redisPort = Integer.parseInt(redisEndpoint.substring(colon + 1).trim());
        } catch (NumberFormatException e) {
            throw new IllegalStateException(REDIS_PROPERTY + " 端口不是整数：" + redisEndpoint, e);
        }
        redisDb1 = Integer.getInteger("login.e2e.redis.db1", DEFAULT_DB_1);
        redisDb2 = Integer.getInteger("login.e2e.redis.db2", DEFAULT_DB_2);
        if (redisDb1 == redisDb2) {
            throw new IllegalStateException("login.e2e.redis.db1 与 db2 必须不同：" + redisDb1);
        }

        prepareFixtureDatabase(baseUrl, dbUser, dbPassword);
        configured = true;
    }

    /**
     * 默认读资源库 {@code redissource}（{@code AliasName=session}，与 mainserver 的
     * {@code RedisConfigLoader} 同一配置源）；本机 Redis 端口变更会同步到该表。
     * 显式 {@code -Dplatform.redis.endpoint=host:port} 仍可覆盖。
     */
    private static String redisEndpointFromResourceDb(String baseUrl, String user, String password) {
        String resourceDbUrl = withDatabase(baseUrl, "resource");
        if (resourceDbUrl.startsWith("jdbc:mysql:") && !resourceDbUrl.contains("permitMysqlScheme")) {
            resourceDbUrl = resourceDbUrl + (resourceDbUrl.contains("?") ? "&" : "?") + "permitMysqlScheme=true";
        }
        String rawUrls;
        try (Connection connection = new DriverManagerDataSource(resourceDbUrl, user, password).getConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement(
                     "SELECT Urls FROM redissource WHERE AliasName = ? AND IsUsing = 1")) {
            statement.setString(1, "session");
            try (java.sql.ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    throw new IllegalStateException("资源库 redissource 缺少启用的 session 节点；"
                            + "请配置 redissource 或用 -D" + REDIS_PROPERTY + "=host:port 覆盖");
                }
                rawUrls = resultSet.getString("Urls");
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取资源库 redissource 失败（url=" + resourceDbUrl
                    + "）；请检查资源库或用 -D" + REDIS_PROPERTY + "=host:port 覆盖", e);
        }
        if (rawUrls == null || rawUrls.isBlank()) {
            throw new IllegalStateException("资源库 redissource.session.Urls 为空");
        }
        String raw = rawUrls.trim();
        if (raw.indexOf(',') >= 0) {
            throw new IllegalStateException("资源库 redissource.session.Urls 配置了多个地址，当前实现只支持单实例：" + rawUrls);
        }
        int slash = raw.lastIndexOf('/');
        if (slash >= 0) {
            if (slash == raw.length() - 1) {
                throw new IllegalStateException("资源库 redissource.session.Urls 地址带空逻辑库编号：" + rawUrls);
            }
            String database = raw.substring(slash + 1).trim();
            try {
                if (Integer.parseInt(database) < 0) {
                    throw new IllegalStateException("资源库 redissource.session.Urls 逻辑库编号不能为负：" + rawUrls);
                }
            } catch (NumberFormatException e) {
                throw new IllegalStateException("资源库 redissource.session.Urls 逻辑库编号不是整数：" + rawUrls, e);
            }
            raw = raw.substring(0, slash).trim();
        }
        return raw;
    }

    private static String jsonString(String json, String field) {
        int index = json.indexOf("\"" + field + "\"");
        if (index < 0) {
            return null;
        }
        int start = json.indexOf('"', json.indexOf(':', index)) + 1;
        int end = json.indexOf('"', start);
        return json.substring(start, end);
    }

    private static void prepareFixtureDatabase(String baseUrl, String user, String password) {
        List<String> statements = readFixtureStatements();
        for (String sql : statements) {
            if (isCreateDatabase(sql)) {
                execute(baseUrl, user, password, List.of(sql));
            }
        }
        List<String> schemaAndSeed = statements.stream().filter(sql -> !isCreateDatabase(sql)).toList();
        execute(withDatabase(baseUrl, FIXTURE_DATABASE), user, password, schemaAndSeed);
    }

    private static void execute(String url, String user, String password, List<String> statements) {
        try (Connection connection = new DriverManagerDataSource(url, user, password).getConnection();
             Statement statement = connection.createStatement()) {
            for (String sql : statements) {
                statement.execute(sql);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("夹具库准备失败（需要 CREATE DATABASE / CREATE / INSERT 权限）：url=" + url, e);
        }
    }

    private static List<String> readFixtureStatements() {
        Path script = fixtureScript();
        String raw;
        try {
            raw = Files.readString(script, StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读不了夹具脚本：" + script, e);
        }
        List<String> statements = new ArrayList<>();
        for (String piece : raw.split(";")) {
            String sql = stripComments(piece);
            if (!sql.isEmpty()) {
                statements.add(sql);
            }
        }
        return statements;
    }

    private static Path fixtureScript() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = List.of(
                cwd.resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT),
                cwd.resolve("..").resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isRegularFile(normalized)) {
                return normalized;
            }
        }
        throw new IllegalStateException("找不到夹具脚本 " + FIXTURE_SCRIPT + "，试过：" + candidates);
    }

    private static String stripComments(String raw) {
        StringBuilder builder = new StringBuilder();
        for (String line : raw.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            builder.append(line).append('\n');
        }
        return builder.toString().trim();
    }

    private static boolean isCreateDatabase(String sql) {
        return sql.trim().toUpperCase(java.util.Locale.ROOT).startsWith("CREATE DATABASE");
    }

    private static String withDatabase(String url, String database) {
        int slash = url.lastIndexOf('/');
        if (slash <= 0) {
            throw new IllegalStateException("JDBC URL 缺少库名位置：" + url);
        }
        int query = url.indexOf('?', slash);
        String suffix = query < 0 ? "" : url.substring(query);
        return url.substring(0, slash + 1) + database + suffix;
    }

    private static void flushRedis(int database) {
        JedisPoolConfig config = new JedisPoolConfig();
        config.setMaxTotal(2);
        config.setMaxIdle(1);
        DefaultJedisClientConfig clientConfig = DefaultJedisClientConfig.builder()
                .connectionTimeoutMillis(2000)
                .socketTimeoutMillis(2000)
                .database(database)
                .build();
        try (JedisPool pool = new JedisPool(config, new HostAndPort(redisHost, redisPort), clientConfig);
             Jedis jedis = pool.getResource()) {
            jedis.flushDB();
        }
    }

    @BeforeEach
    void startGateway() throws Exception {
        Assumptions.assumeTrue(configured, "外部环境未配置，跳过");
        flushRedis(redisDb1);
        flushRedis(redisDb2);

        channelStub = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        channelStub.createContext("/verify", exchange -> {
            byte[] response = "{\"code\":1,\"data\":{\"channelID\":0,\"thirdAccount\":\"openid-1\"}}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        channelStub.start();
        String channelUrl = "http://127.0.0.1:" + channelStub.getAddress().getPort() + "/verify";

        Map<String, PeerCallHandler> handlers = new LinkedHashMap<>();
        handlers.putAll(PeerBindings.bind(AccountContract.class,
                request -> new AccountResolveReply(ACCOUNT_ID, false, false, false),
                AccountCalls.accountCodecs()));
        handlers.putAll(PeerBindings.bind(UserResolveContract.class,
                request -> UserResolveReply.ok(USER_ID, true, request.zoneId(), request.zoneId(),
                        "127.0.0.1:61234"),
                AccountCalls.userCodecs()));
        handlers.putAll(PeerBindings.bind(UserRolesContract.class,
                request -> new UserRolesReply(List.of()), AccountCalls.userRolesCodecs()));
        rpcServer = RpcServer.start(RPC_PORT, new PeerCallServer(handlers).bind());

        LoginProperties.Redis redis1 = new LoginProperties.Redis("session", redisHost, redisPort,
                redisDb1, 8, 4, 1500, 2000, 2000);
        LoginProperties.Redis redis2 = new LoginProperties.Redis("session", redisHost, redisPort,
                redisDb2, 8, 4, 1500, 2000, 2000);
        LoginProperties.Environment environment2 = new LoginProperties.Environment(2, null, redis2,
                null, null, null, null, null, null, null, null, null, null, null);
        LoginProperties root = new LoginProperties(
                new LoginProperties.Session(3600),
                redis1,
                List.of(),
                new LoginProperties.Account("127.0.0.1:" + RPC_PORT, "", 2000),
                new LoginProperties.Resource(resourceUrl, dbUser, dbPassword, "", 60_000L),
                LoginProperties.RateLimit.disabled(),
                new LoginProperties.Channel(Map.of("sdk",
                        new LoginProperties.Endpoint(channelUrl, 1000, 2000, "channelID", "thirdAccount"))),
                LoginProperties.IpRisk.disabled(),
                LoginProperties.Challenge.disabled(),
                LoginProperties.Trust.disabled(),
                "testgame",
                LoginProperties.Mobile.DEFAULT,
                LoginProperties.Canary.disabled(),
                new LoginProperties.PackageState(30_000L),
                LoginProperties.Risk.DEFAULT,
                List.of(LoginProperties.Environment.inherit(1), environment2));

        LoginEnvironmentFactory factory = new LoginEnvironmentFactory(
                new JedisSessionRedisFactory(), Clock.systemUTC());
        env1 = factory.create(root.environments().get(0), root);
        env2 = factory.create(root.environments().get(1), root);
        LoginGatewayController gateway = new LoginGatewayController(
                new LoginEnvironmentRegistry(List.of(env1, env2)));

        tools.jackson.databind.json.JsonMapper.Builder jsonBuilder =
                tools.jackson.databind.json.JsonMapper.builder();
        new JacksonConfig().strictLoginJson().customize(jsonBuilder);
        mvc = MockMvcBuilders.standaloneSetup(gateway)
                .setControllerAdvice(new ApiExceptionHandler())
                .setMessageConverters(new JacksonJsonHttpMessageConverter(jsonBuilder.build()))
                .build();
    }

    @AfterEach
    void stopGateway() {
        if (channelStub != null) {
            channelStub.stop(0);
            channelStub = null;
        }
        if (rpcServer != null) {
            rpcServer.close();
            rpcServer = null;
        }
        if (env1 != null) {
            env1.close();
            env1 = null;
        }
        if (env2 != null) {
            env2.close();
            env2 = null;
        }
        if (configured) {
            try {
                flushRedis(redisDb1);
                flushRedis(redisDb2);
            } catch (RuntimeException ignored) {
                // 清理失败不覆盖主断言结果（下一次运行开始前也会 flush）。
            }
        }
    }

    @Test
    void environmentsAreIsolatedByRealRedisLogicalDatabase() throws Exception {
        assertNotEquals(env1.sessionRedis(), env2.sessionRedis());
        assertEquals(redisDb1, env1.properties().redis().database());
        assertEquals(redisDb2, env2.properties().redis().database());

        String ticket1 = authTicket("1");
        String ticket2 = authTicket("2");

        // 环境 1 的登录票据写在 DB1；环境 2 的 Redis (DB2) 里读不到，必须 401。
        mvc.perform(post("/login/2/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket1 + "\",\"packageId\":\"1001\",\"clientAssetBuild\":\"b-shell-0\"}"))
                .andExpect(status().isUnauthorized());

        String choose1 = mvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket1 + "\",\"zoneId\":101,\"packageId\":\"1001\",\"clientAssetBuild\":\"b-shell-0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zoneId").value(101))
                .andExpect(jsonPath("$.userId").value(USER_ID))
                .andReturn().getResponse().getContentAsString();
        String token1 = jsonString(choose1, "sessionId");
        assertNotNull(token1);
        assertNotNull(env1.sessionRedis().get("st_" + token1), "环境 1 会话必须落在逻辑库 " + redisDb1);
        assertNull(env2.sessionRedis().get("st_" + token1), "环境 2 的逻辑库不得看到环境 1 的会话");
        assertEquals(token1, env1.sessionRedis().get("si_" + USER_ID));
        assertNull(env2.sessionRedis().get("si_" + USER_ID));
        assertNotNull(env1.sessionRedis().get("sloc_" + USER_ID));
        assertNull(env2.sessionRedis().get("sloc_" + USER_ID));

        // 环境 2 的票据/会话同样只能在 DB2；并且可选择同一 userId 的不同区服而不覆盖 env1。
        String choose2 = mvc.perform(post("/login/2/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket2 + "\",\"zoneId\":102,\"packageId\":\"1001\",\"clientAssetBuild\":\"b-shell-0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zoneId").value(102))
                .andExpect(jsonPath("$.userId").value(USER_ID))
                .andReturn().getResponse().getContentAsString();
        String token2 = jsonString(choose2, "sessionId");
        assertNotNull(token2);
        assertNotEquals(token1, token2);
        assertNotNull(env2.sessionRedis().get("st_" + token2));
        assertNull(env1.sessionRedis().get("st_" + token2));
        assertEquals(token2, env2.sessionRedis().get("si_" + USER_ID));
        assertEquals(token1, env1.sessionRedis().get("si_" + USER_ID),
                "两个环境同 userId 的 si_ 键互不覆盖");
    }

    @Test
    void packageVisibilityUsesRealResourceDbAndEnvSpecificRows() throws Exception {
        PackageVisibility env1Visibility = env1.packageVisibility();
        PackageVisibility env2Visibility = env2.packageVisibility();
        assertTrue(env1Visibility.enabled());
        assertTrue(env2Visibility.enabled());
        assertEquals("2.0", env1Visibility.resolveVersion(),
                "包版本必须取真实 commonconfig.defaultPackageVersion（不能退回 1.0）");

        PackageVisibility.Decision d1 = env1Visibility.evaluate("1001");
        assertTrue(d1.filtered());
        assertEquals("2.0", d1.version());
        assertEquals(PackageVisibility.Verdict.ALLOW, d1.verdict(zone(101)));
        assertEquals(PackageVisibility.Verdict.DENY, d1.verdict(zone(102)));
        assertEquals(PackageVisibility.Verdict.HIDDEN, d1.verdict(zone(103)));
        assertEquals(PackageVisibility.Verdict.DENY, d1.verdict(zone(104)));

        String ticket1 = authTicket("1");
        mvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket1 + "\",\"packageId\":\"1001\",\"clientAssetBuild\":\"b-shell-0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(2))
                .andExpect(jsonPath("$.zones[0].zoneId").value(101))
                .andExpect(jsonPath("$.zones[0].zoneUnitId").value(101))
                .andExpect(jsonPath("$.zones[0].hostPort").value("127.0.0.1:61234"))
                .andExpect(jsonPath("$.zones[0].state").value("OPEN"))
                .andExpect(jsonPath("$.zones[0].selectable").value(true))
                .andExpect(jsonPath("$.zones[1].zoneId").value(105))
                .andExpect(jsonPath("$.zones[1].state").value("FULL"))
                .andExpect(jsonPath("$.zones[1].selectable").value(false));

        // 环境 2 命中同一包 id 的另一行（规则为空）：所有区服可见。
        String ticket2 = authTicket("2");
        mvc.perform(post("/login/2/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticket2 + "\",\"packageId\":\"1001\",\"clientAssetBuild\":\"b-shell-0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(5));

        // 查不到配置 / IsUsing=0：fail-open，列表保留全部区服。
        String ticketFailOpen = authTicket("1");
        mvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticketFailOpen + "\",\"packageId\":\"1002\",\"clientAssetBuild\":\"b-shell-0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(5));
        mvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + ticketFailOpen + "\",\"packageId\":\"9999\",\"clientAssetBuild\":\"b-shell-0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zones.length()").value(5));

        // Deny 与 Allowed 未命中：/choose 必须拒绝。
        mvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + authTicket("1")
                                + "\",\"zoneId\":102,\"packageId\":\"1001\",\"clientAssetBuild\":\"b-shell-0\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason").value("ZONE_PACKAGE_DENIED"));
        mvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + authTicket("1")
                                + "\",\"zoneId\":104,\"packageId\":\"1001\",\"clientAssetBuild\":\"b-shell-0\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.reason").value("ZONE_PACKAGE_DENIED"));

        // Hidden：列表不展示，但允许直接选服。
        mvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + authTicket("1")
                                + "\",\"zoneId\":103,\"packageId\":\"1001\",\"clientAssetBuild\":\"b-shell-0\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.zoneId").value(103));

        // packageId 必填且格式非法 → 400。
        mvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + authTicket("1") + "\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/login/1/zones").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + authTicket("1") + "\",\"packageId\":\"01001\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/login/1/choose").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"loginTicket\":\"" + authTicket("1")
                                + "\",\"zoneId\":101,\"packageId\":\"abc\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void onlyEnvScopedRoutesExist() throws Exception {
        mvc.perform(post("/login/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"ok\"}"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/login/abc/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"ok\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.reason").value("INVALID_ENV_ID"));
        mvc.perform(post("/login/0/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"ok\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/login/99/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"ok\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.reason").value("ENV_NOT_FOUND"));
    }

    private LoginProperties.Zone zone(int zoneId) {
        return env1.zoneDirectory().find(zoneId)
                .orElseThrow(() -> new AssertionError("真实目录里没有区服：" + zoneId));
    }

    private String authTicket(String envId) throws Exception {
        String body = mvc.perform(post("/login/" + envId + "/auth").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"platform\":\"sdk\",\"token\":\"ok\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String ticket = jsonString(body, "loginTicket");
        assertNotNull(ticket, "auth 响应缺少 loginTicket：" + body);
        return ticket;
    }
}
