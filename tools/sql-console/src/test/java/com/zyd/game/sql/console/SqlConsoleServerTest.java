package com.zyd.game.sql.console;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** HTTP 层：路由、JSON 形状、CSV 下载头。 */
public class SqlConsoleServerTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final HttpClient client = HttpClient.newHttpClient();
    private FakeSqlSessions sessions;
    private HttpServer server;
    private String base;

    @Before
    public void setUp() throws Exception {
        Path state = folder.getRoot().toPath();
        sessions = new FakeSqlSessions();
        SqlConsoleService service = new SqlConsoleService(
                new ProfileStore(state.resolve("profiles.json")),
                new HistoryStore(state.resolve("history.json")),
                new ResultIndex(),
                sessions,
                new FakeDdlService(),
                1000,
                30);
        server = SqlConsoleServer.start(0, service);
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @After
    public void tearDown() {
        server.stop(0);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(base + path))
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private String createProfile(String name) throws Exception {
        String json = "{\"name\":\"" + name + "\",\"url\":\"jdbc:mariadb://127.0.0.1:3306/testdb\","
                + "\"user\":\"u\",\"password\":\"top-secret\",\"rememberPassword\":true}";
        HttpResponse<String> response = post("/api/profiles", json);
        assertEquals(200, response.statusCode());
        JsonObject profile = JsonParser.parseString(response.body()).getAsJsonObject()
                .getAsJsonObject("profile");
        return profile.get("id").getAsString();
    }

    @Test
    public void servesIndexPage() throws Exception {
        HttpResponse<String> response = get("/");
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("SQL 控制台"));
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
    }

    @Test
    public void profileListNeverExposesPassword() throws Exception {
        createProfile("本地");
        HttpResponse<String> response = get("/api/profiles");
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("本地"));
        assertFalse(response.body().contains("top-secret"));
    }

    @Test
    public void executeReturnsReportAndHistory() throws Exception {
        String id = createProfile("本地");
        HttpResponse<String> response = post("/api/execute?id=" + id, "select 1");
        assertEquals(200, response.statusCode());
        JsonObject report = JsonParser.parseString(response.body()).getAsJsonObject();
        assertTrue(report.get("ok").getAsBoolean());
        assertEquals("testdb", report.get("database").getAsString());
        assertEquals("select 1", sessions.executedSql().get(0));

        HttpResponse<String> history = get("/api/history");
        assertTrue(history.body().contains("select 1"));
    }

    @Test
    public void exportStreamsCsvAttachment() throws Exception {
        String id = createProfile("本地");
        sessions.exportRows = List.of(List.of("1"), List.of("2"));
        HttpResponse<String> executed = post("/api/execute?id=" + id, "select 1");
        String resultId = JsonParser.parseString(executed.body()).getAsJsonObject()
                .get("resultId").getAsString();

        HttpResponse<String> response = get("/api/export?resultId=" + resultId + "&index=0");
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("text/csv"));
        assertTrue(response.headers().firstValue("Content-Disposition").orElse("").contains("attachment"));
        assertTrue(response.body().startsWith("\uFEFF"));
        // 导出走 stream：包含导出那一刻的全部行，而不是页面预览取回的那几行。
        assertTrue(response.body().contains("1\r\n"));
        assertTrue(response.body().contains("2\r\n"));
        assertEquals("select 1", sessions.streamedSql.get(0));
    }

    @Test
    public void exportOfUpdateIsBadRequest() throws Exception {
        String id = createProfile("本地");
        sessions.next = new SqlSessions.Execution(
                List.of(new StatementResult(0, "update t set a=1", 1, null, null, 3, false, null)),
                "testdb", 2, -1, null);
        HttpResponse<String> executed = post("/api/execute?id=" + id, "update t set a=1");
        String resultId = JsonParser.parseString(executed.body()).getAsJsonObject()
                .get("resultId").getAsString();

        HttpResponse<String> response = get("/api/export?resultId=" + resultId + "&index=0");
        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("没有查询结果"));
    }

    @Test
    public void ddlScopesAreServed() throws Exception {
        HttpResponse<String> response = get("/api/ddl/scopes");
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"user\""));
        assertTrue(response.body().contains("\"sharded\":true"));
    }

    @Test
    public void ddlPlanIsServed() throws Exception {
        String id = createProfile("本地");
        HttpResponse<String> response = post("/api/ddl/plan?id=" + id + "&scope=user&appScopes=", "");
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("user_z1"));
        assertTrue(response.body().contains("\"databases\":1"));
    }

    @Test
    public void ddlRunIsServed() throws Exception {
        String id = createProfile("本地");
        HttpResponse<String> response = post("/api/ddl/run?id=" + id + "&scope=user&appScopes=a/b",
                "create table if not exists t (id int)");
        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("\"ok\":true"));
        assertTrue(response.body().contains("成功 1"));
    }

    @Test
    public void connectFailureIsReportedAsBadRequest() throws Exception {
        String id = createProfile("本地");
        sessions.failConnect = true;
        HttpResponse<String> response = post("/api/connect?id=" + id, "");
        assertEquals(400, response.statusCode());
        assertTrue(response.body().contains("连接失败"));
    }

    @Test
    public void unknownEndpointIs404() throws Exception {
        assertEquals(404, get("/api/nope").statusCode());
    }

    @Test
    public void missingIdIs400() throws Exception {
        assertEquals(400, post("/api/execute", "select 1").statusCode());
    }
}
