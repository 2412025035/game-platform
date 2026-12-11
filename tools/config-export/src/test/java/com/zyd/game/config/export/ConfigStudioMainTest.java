package com.zyd.game.config.export;

import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * config-studio 的 HTTP 面：页面能取到、扫描能列出单元、校验返回 JSON、未知接口 404、目录记忆。
 *
 * <p><b>为什么起真端口</b>：端点路由、请求体读取（纯文本一行一个路径）、
 * 「校验不通过是 200 + ok:false 而不是 5xx」都在 HTTP 层，只测服务层盖不到。
 * 用 {@code port=0} 让系统分配，避免与开发机上正在跑的工具撞端口。
 *
 * <p><b>为什么用假后端</b>：本用例要验的是路由与序列化，不需要真的跑 Luban；
 * Luban 的真实行为由 {@code LubanStudioServiceTest} 覆盖。
 */
public class ConfigStudioMainTest {

    private HttpServer server;

    private Path root;

    private Path stateFile;

    private final HttpClient client = HttpClient.newHttpClient();

    @Before
    public void startServer() throws IOException {
        root = Files.createTempDirectory("studio-http");
        // 让 browse 能展示「这个子目录里有一个 Luban 工程」。
        Path item = Files.createDirectories(root.resolve("item"));
        Files.writeString(item.resolve("luban.conf"), "{}", StandardCharsets.UTF_8);
        stateFile = root.resolve("roots.json");
        server = ConfigStudioMain.start(0, new FakeBackend(), root, new RootsStore(stateFile));
    }

    @After
    public void stopServer() throws IOException {
        if (server != null) {
            server.stop(0);
        }
        if (root != null && Files.exists(root)) {
            try (var paths = Files.walk(root)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path))
                        .header("Content-Type", "text/plain; charset=utf-8")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> delete(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).DELETE().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    @Test
    public void 页面资源能取到且引用构建产物() throws Exception {
        HttpResponse<String> response = get("/");

        assertEquals(200, response.statusCode());
        assertTrue("页面要引用 /studio/assets/ 下的构建资源", response.body().contains("/studio/assets/"));
        assertTrue("不允许引 CDN", !response.body().contains("http://") && !response.body().contains("https://"));
    }

    @Test
    public void 构建资源与构建信息都能取到() throws Exception {
        String html = get("/").body();
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("(/studio/assets/[^\"]+\\.js)").matcher(html);
        assertTrue("页面里找不到脚本资源：" + html, matcher.find());

        HttpResponse<String> script = get(matcher.group(1));
        assertEquals(200, script.statusCode());
        assertTrue("脚本要以 JS 类型返回，实际：" + script.headers().firstValue("Content-Type").orElse(""),
                script.headers().firstValue("Content-Type").orElse("").startsWith("text/javascript"));

        HttpResponse<String> info = get("/studio/build-info.json");
        assertEquals(200, info.statusCode());
        assertTrue("build-info.json 要带 sourcesHash：" + info.body(), info.body().contains("sourcesHash"));
    }

    @Test
    public void 静态资源不允许目录穿越() throws Exception {
        assertEquals(404, get("/studio/../pom.xml").statusCode());
        assertEquals(404, get("/studio/%2e%2e/pom.xml").statusCode());
        assertEquals("不在白名单扩展名里的文件不提供", 404, get("/studio/index.html.bak").statusCode());
    }

    @Test
    public void 扫描返回单元与产物() throws Exception {
        HttpResponse<String> response = get("/api/scan?root=" + encodeURI(root.toString()));

        assertEquals(200, response.statusCode());
        assertTrue(response.body(), response.body().contains("\"table\":\"currency\""));
        assertTrue(response.body(), response.body().contains("\"currency\""));
    }

    @Test
    public void 校验通过时返回ok为真() throws Exception {
        HttpResponse<String> response = post("/api/check", root.resolve("Data/item/currency.xlsx").toString());

        assertEquals(200, response.statusCode());
        assertTrue(response.body(), response.body().contains("\"ok\":true"));
    }

    @Test
    public void 页面用本地组件库而不是CDN() throws Exception {
        HttpResponse<String> page = get("/");
        assertFalse("不允许引 CDN（离线机器上会变成白页）",
                page.body().contains("unpkg") || page.body().contains("cdn."));

        HttpResponse<String> css = get("/studio/build-info.json");
        assertEquals(200, css.statusCode());
    }

    @Test
    public void 浏览目录列出子目录与工程数量() throws Exception {
        HttpResponse<String> response = get("/api/browse?path=" + encodeURI(root.toString()));

        assertEquals(200, response.statusCode());
        assertTrue(response.body(), response.body().contains("\"descriptorsHere\":0"));
        assertTrue(response.body(), response.body().contains("\"name\":\"item\""));
        assertTrue("子目录要带上是否有 Luban 工程",
                response.body().contains("\"descriptors\":1"));
    }

    @Test
    public void 产物目录由工程目录推导到server子目录() throws Exception {
        HttpResponse<String> response = get("/api/scan?root=" + encodeURI(root.toString()));

        assertEquals(200, response.statusCode());
        String expectedOut = root.resolve("common_conf").resolve("server")
                .toAbsolutePath().normalize().toString().replace("\\", "\\\\");
        assertTrue("scan 要告诉页面产物目录在哪：" + response.body(),
                response.body().contains("\"out\":\"" + expectedOut + "\""));
    }

    /**
     * 以 {@code export} 为锚点：无论选工程根、工程根/export 还是它的子目录，
     * 产物都落在同一个 {@code <export 的同级>/common_conf/server} —— 否则会出现两个产物目录，
     * 而服务端只读其中一个。
     */
    @Test
    public void 以export为锚点时产物落在同级common_conf的server下() {
        // 根目录名与项目无关：推导只认「往上最近的 export」，不认任何写死的工程名。
        Path repo = root.resolve("repo");
        Path export = repo.resolve("export");
        Path expected = repo.resolve("common_conf").resolve("server").toAbsolutePath().normalize();

        assertEquals("选工程根时以 export 为锚点", expected, ConfigStudioMain.derivedOut(repo));
        assertEquals(expected, ConfigStudioMain.derivedOut(export));
        assertEquals(expected, ConfigStudioMain.derivedOut(export.resolve("luban")));
    }

    @Test
    public void 目录记忆按最近使用排序并能移除() throws Exception {
        Path first = root.resolve("export");
        Path second = root.resolve("export").resolve("luban");

        assertEquals(200, post("/api/roots?path=" + encodeURI(first.toString()), "").statusCode());
        HttpResponse<String> added = post("/api/roots?path=" + encodeURI(second.toString()), "");
        assertEquals(200, added.statusCode());
        assertEquals(List.of(normalize(second), normalize(first)), rootsOf(added));

        HttpResponse<String> again = post("/api/roots?path=" + encodeURI(first.toString()), "");
        assertEquals(List.of(normalize(first), normalize(second)), rootsOf(again));

        assertEquals(List.of(normalize(first), normalize(second)),
                new RootsStore(stateFile).roots());

        HttpResponse<String> removed = delete("/api/roots?path=" + encodeURI(first.toString()));
        assertEquals(200, removed.statusCode());
        assertEquals(List.of(normalize(second)), rootsOf(removed));
    }

    @Test
    public void 目录记忆最多保留十个且去重() throws IOException {
        RootsStore store = new RootsStore(root.resolve("cap-roots.json"));
        for (int i = 0; i < 12; i++) {
            store.remember(root.resolve("dir" + i));
        }
        assertEquals(10, store.roots().size());
        assertEquals(normalize(root.resolve("dir11")), store.first());

        store.remember(root.resolve("dir11"));
        assertEquals("重复记住同一个目录不该新增一条", 10, store.roots().size());
    }

    @Test
    public void 目录记忆缺参数是400() throws Exception {
        assertEquals(400, post("/api/roots", "").statusCode());
    }

    @Test
    public void 没选单元是400而不是静默成功() throws Exception {
        HttpResponse<String> response = post("/api/check", "");

        assertEquals(400, response.statusCode());
        assertTrue(response.body(), response.body().contains("error"));
    }

    @Test
    public void 未知接口是404() throws Exception {
        assertEquals(404, get("/api/nope").statusCode());
    }

    private static String normalize(Path path) {
        return path.toAbsolutePath().normalize().toString();
    }

    private static List<String> rootsOf(HttpResponse<String> response) {
        com.google.gson.JsonObject json =
                com.google.gson.JsonParser.parseString(response.body()).getAsJsonObject();
        List<String> values = new java.util.ArrayList<>();
        json.getAsJsonArray("roots").forEach(item -> values.add(item.getAsString()));
        return values;
    }

    private static String encodeURI(String text) {
        return java.net.URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    /** 只负责返回固定形状，让用例专注于路由与序列化。 */
    private static final class FakeBackend implements StudioBackend {

        @Override
        public List<StudioReport.WorkbookItem> scan(Path root) {
            Path file = root.resolve("Data").resolve("item").resolve("currency.xlsx");
            return List.of(new StudioReport.WorkbookItem(file, "currency", file, List.of("currency")));
        }

        @Override
        public StudioReport.CheckReport check(List<Path> units) {
            return new StudioReport.CheckReport(List.of(new StudioReport.WorkbookReport(
                    units.get(0), "currency", units.get(0), List.of("currency"), List.of(), List.of())));
        }

        @Override
        public StudioReport.ExportReport export(List<Path> units, Path outDir) {
            return new StudioReport.ExportReport(List.of(), outDir.resolve("manifest.jsonl"),
                    List.of(), List.of(), List.of());
        }
    }
}
