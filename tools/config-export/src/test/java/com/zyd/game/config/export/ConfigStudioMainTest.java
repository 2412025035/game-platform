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
 * config-studio 的 HTTP 面：页面能取到、扫描能列出描述符、校验返回 JSON、未知接口 404。
 *
 * <p><b>为什么这条要起真端口</b>：端点路由、请求体读取（纯文本一行一个路径）、
 * 以及「校验不通过是 200 + ok:false 而不是 5xx」这三件事都在 HTTP 层，
 * 只测服务层盖不到。用 {@code port=0} 让系统分配，避免与开发机上正在跑的工具撞端口。
 */
public class ConfigStudioMainTest {

    private static final String DESCRIPTOR = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Table name="item.currency" workbook="currency.xlsx">
              <Sheet name="基础货币" table="currency" labelRow="1" dataStartRow="3">
                <Field name="id"   column="编号" type="int" key="true"/>
                <Field name="name" column="名字" type="string:..32"/>
              </Sheet>
            </Table>
            """;

    private HttpServer server;

    private Path root;

    private Path stateFile;

    private final HttpClient client = HttpClient.newHttpClient();

    @Before
    public void startServer() throws IOException {
        root = Files.createTempDirectory("studio-http");
        Path item = Files.createDirectories(root.resolve("item"));
        Files.writeString(item.resolve("currency.table.xml"), DESCRIPTOR, StandardCharsets.UTF_8);
        ConfigStudioService service = new ConfigStudioService(workbook -> List.of(
                TestDescriptors.table("基础货币", new String[]{"编号", "名字"}, new String[]{"1101001", "铜钱"})));
        // 记忆文件必须落在临时目录：默认位置是用户目录，用例不能去写它。
        stateFile = root.resolve("roots.json");
        server = ConfigStudioMain.start(0, service, root, new RootsStore(stateFile));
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
    public void 扫描返回描述符与产物() throws Exception {
        HttpResponse<String> response = get("/api/scan?root=" + encodeURI(root.toString()));

        assertEquals(200, response.statusCode());
        assertTrue(response.body(), response.body().contains("\"table\":\"item.currency\""));
        assertTrue(response.body(), response.body().contains("\"currency\""));
    }

    @Test
    public void 校验通过时返回ok为真() throws Exception {
        String body = root.resolve("item/currency.table.xml").toString();

        HttpResponse<String> response = post("/api/check", body);

        assertEquals(200, response.statusCode());
        assertTrue(response.body(), response.body().contains("\"ok\":true"));
    }

    @Test
    public void 页面用本地组件库而不是CDN() throws Exception {
        // 组件库（Vue + Element Plus）是构建产物的一部分，页面本身不再引任何外部地址。
        HttpResponse<String> page = get("/");
        assertFalse("不允许引 CDN（离线机器上会变成白页）",
                page.body().contains("unpkg") || page.body().contains("cdn."));

        HttpResponse<String> css = get("/studio/build-info.json");
        assertEquals(200, css.statusCode());
    }

    @Test
    public void 浏览目录列出子目录与描述符数量() throws Exception {
        HttpResponse<String> response = get("/api/browse?path=" + encodeURI(root.toString()));

        assertEquals(200, response.statusCode());
        assertTrue(response.body(), response.body().contains("\"descriptorsHere\":0"));
        assertTrue(response.body(), response.body().contains("\"name\":\"item\""));
        assertTrue("子目录要带上描述符数量（界面上显示成提示）",
                response.body().contains("\"descriptors\":1"));
    }

    @Test
    public void 产物目录由描述符目录推导() throws Exception {
        HttpResponse<String> response = get("/api/scan?root=" + encodeURI(root.toString()));

        assertEquals(200, response.statusCode());
        String expectedOut = root.resolve("common_conf").toAbsolutePath().normalize().toString()
                .replace("\\", "\\\\");
        assertTrue("scan 要告诉页面产物目录在哪：" + response.body(),
                response.body().contains("\"out\":\"" + expectedOut + "\""));
    }

    /**
     * 2026-11-30 实测的错法：把描述符根选成 {@code platform}（{@code export} 的上一级）时，
     * 旧实现退回「根的同级」，产物被推到 {@code G:\c5001D_JDK21\common_conf} —— 跑到工程外面，
     * 而服务端读的是 {@code platform/common_conf}，页面却显示成功。
     * 现在没有 {@code export} 锚点时落在所选目录下，所以「选 platform」与「选 platform/export」
     * 得到同一个产物目录。
     */
    @Test
    public void 没有export锚点时产物落在所选目录下而不是上一级() {
        Path platform = root.resolve("platform");
        Path export = platform.resolve("export");
        Path expected = platform.resolve("common_conf").toAbsolutePath().normalize();

        assertEquals("选 platform 时产物不能跑到它的上一级", expected,
                ConfigStudioMain.derivedOut(platform));
        assertEquals("选 platform/export 时以 export 为锚点，结果必须与上面相同", expected,
                ConfigStudioMain.derivedOut(export));
        assertEquals("选 platform/export/物品 时同样以 export 为锚点", expected,
                ConfigStudioMain.derivedOut(export.resolve("物品")));
    }

    /**
     * 目录选择器会提示「这个目录下有 N 个描述符，可以直接用」，所以 {@code export/物品} 这种子目录
     * 是会被真选中的。以它为根时产物必须仍落在 {@code <export 的父目录>/common_conf}，
     * 否则会出现两个产物目录（{@code platform/common_conf} 与
     * {@code platform/export/common_conf}），服务端只读其中一个。
     */
    @Test
    public void 选了export下面的子目录时产物仍落在export的同级common_conf() {
        Path exportRoot = root.resolve("export");

        Path expected = exportRoot.resolveSibling("common_conf").toAbsolutePath().normalize();

        assertEquals(expected, ConfigStudioMain.derivedOut(exportRoot.resolve("物品")));
        assertEquals(expected, ConfigStudioMain.derivedOut(exportRoot));
    }

    /**
     * 目录记忆（2026-11-30 用户要求）：下拉框保留多个目录，最近用的排最前；
     * 关掉服务再开还在（落在文件里，不是内存），并且可以移除。
     */
    @Test
    public void 目录记忆按最近使用排序并能移除() throws Exception {
        Path first = root.resolve("export");
        Path second = root.resolve("export").resolve("物品");

        assertEquals(200, post("/api/roots?path=" + encodeURI(first.toString()), "").statusCode());
        HttpResponse<String> added = post("/api/roots?path=" + encodeURI(second.toString()), "");
        assertEquals(200, added.statusCode());
        assertEquals(List.of(normalize(second), normalize(first)), rootsOf(added));

        // 再用一次第一个 → 移到最前，这就是页面默认选中的「上次用的那个」
        HttpResponse<String> again = post("/api/roots?path=" + encodeURI(first.toString()), "");
        assertEquals(List.of(normalize(first), normalize(second)), rootsOf(again));

        // 重启（新建一个 store 读同一个文件）后记忆还在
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

    @Test
    public void 没选工作簿是400而不是静默成功() throws Exception {
        HttpResponse<String> response = post("/api/check", "");

        assertEquals(400, response.statusCode());
        assertTrue(response.body(), response.body().contains("error"));
    }

    @Test
    public void 未知接口是404() throws Exception {
        assertEquals(404, get("/api/nope").statusCode());
    }

    private static String encodeURI(String text) {
        return java.net.URLEncoder.encode(text, StandardCharsets.UTF_8);
    }
}
