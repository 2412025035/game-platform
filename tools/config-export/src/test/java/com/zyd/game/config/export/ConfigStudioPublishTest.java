package com.zyd.game.config.export;

import com.sun.net.httpserver.HttpServer;
import com.zyd.game.config.runtime.ConfigManifest;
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
import java.util.Comparator;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@code /api/publish}：把导出的产物整体发布到开发环境目录。
 *
 * <p>起真端口：要验的是「路由 + 请求体 + 状态码」。后端用假实现，因为本用例要断言的是
 * <b>发布行为</b>（拷贝 + 快照标识），不是 Luban 导出（那由 {@code LubanStudioServiceTest} 覆盖）。
 */
public class ConfigStudioPublishTest {

    private HttpServer server;

    private Path root;

    private Path publishDir;

    private final HttpClient client = HttpClient.newHttpClient();

    @Before
    public void startServer() throws IOException {
        root = Files.createTempDirectory("studio-publish-root-");
        publishDir = Files.createTempDirectory("studio-publish-target-");
        server = ConfigStudioMain.start(0, new FakeBackend(), root,
                new RootsStore(root.resolve("roots.json")), publishDir);
    }

    @After
    public void stopServer() {
        if (server != null) {
            server.stop(0);
        }
        delete(root);
        delete(publishDir);
    }

    @Test
    public void publishesSnapshotToConfiguredDir() throws Exception {
        HttpResponse<String> response = post("/api/publish?root="
                + java.net.URLEncoder.encode(root.toString(), StandardCharsets.UTF_8), root + "/a.xlsx");

        assertEquals(response.body(), 200, response.statusCode());
        assertTrue("要回快照标识：" + response.body(), response.body().contains("\"snapshotId\""));
        assertTrue("发布目录里必须有清单",
                Files.isRegularFile(publishDir.resolve("manifest.jsonl")));
        assertTrue(Files.isRegularFile(publishDir.resolve("item_tbcurrency.json")));
    }

    @Test
    public void rejectsWhenPublishDirNotConfigured() throws Exception {
        HttpServer noDir = ConfigStudioMain.start(0, new FakeBackend(), root,
                new RootsStore(root.resolve("roots2.json")), null);
        try {
            int port = noDir.getAddress().getPort();
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + port + "/api/publish?root="
                                    + java.net.URLEncoder.encode(root.toString(), StandardCharsets.UTF_8)))
                    .header("Content-Type", "text/plain; charset=utf-8")
                    .POST(HttpRequest.BodyPublishers.ofString(root + "/a.xlsx", StandardCharsets.UTF_8))
                    .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            assertEquals(400, response.statusCode());
            assertTrue(response.body(), response.body().contains("没有配置开发环境发布目录"));
        } finally {
            noDir.stop(0);
        }
    }

    private HttpResponse<String> post(String path, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path))
                .header("Content-Type", "text/plain; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static void delete(Path dir) {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (var paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // 清理失败不影响断言
                }
            });
        } catch (IOException ignored) {
            // 同上
        }
    }

    /** 只负责「写出一份合法快照」，让用例专注于发布行为。 */
    private static final class FakeBackend implements StudioBackend {

        @Override
        public List<StudioReport.WorkbookItem> scan(Path root) {
            return List.of();
        }

        @Override
        public StudioReport.CheckReport check(List<Path> units) {
            return new StudioReport.CheckReport(List.of());
        }

        @Override
        public StudioReport.ExportReport export(List<Path> units, Path outDir) throws IOException {
            Files.createDirectories(outDir);
            byte[] data = "[{\"id\":1}]".getBytes(StandardCharsets.UTF_8);
            Files.write(outDir.resolve("item_tbcurrency.json"), data);
            ConfigManifest.write(outDir, List.of(new ConfigManifest.Entry(
                    "currency", "item_tbcurrency.json", ConfigManifest.sha256Hex(data), data.length)));
            return new StudioReport.ExportReport(
                    List.of(outDir.resolve("item_tbcurrency.json")),
                    outDir.resolve(ConfigManifest.FILE_NAME),
                    List.of(new StudioReport.ManifestEntry("currency", "item_tbcurrency.json", 1,
                            ConfigManifest.sha256Hex(data))),
                    List.of(),
                    List.of());
        }
    }
}
