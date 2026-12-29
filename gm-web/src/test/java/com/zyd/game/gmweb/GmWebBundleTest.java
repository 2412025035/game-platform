package com.zyd.game.gmweb;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <b>前端构建接入 Maven 的守卫</b>：产物不再提交进仓库，由 frontend-maven-plugin 在
 * {@code generate-resources} 阶段生成到 {@code target/dist}，再由 resources 复制进
 * {@code target/classes}（jar 根目录）。
 *
 * <p>守卫的是链路接对了：
 * <ul>
 * <li>产物真实生成且引用本地资源、加载运行时 config.js；</li>
 * <li>jar 根（target/classes）的前端文件与 target/dist 完全一致 —— Maven 只复制不删除，
 * 旧 hash 文件会残留在 target/classes 里被打进 jar；</li>
 * <li>没有把 node_modules 带进产物。</li>
 * </ul>
 */
public class GmWebBundleTest {

    private static final Path MODULE = Path.of("").toAbsolutePath();

    private static final Path BUNDLE = MODULE.resolve("target/dist");

    private static final Path CLASSES = MODULE.resolve("target/classes");

    @Test
    public void 产物存在且引用本地资源() throws IOException {
        Path index = BUNDLE.resolve("index.html");
        assertTrue("前端产物缺失：" + index + "（应先执行 mvn generate-resources / npm run build）",
                Files.isRegularFile(index));

        String html = Files.readString(index, StandardCharsets.UTF_8);
        assertTrue("产物必须引用 /assets/ 下的构建资源：" + html, html.contains("/assets/"));
        assertFalse("产物不允许引 CDN（离线机器上会变成白页）",
                html.contains("http://") || html.contains("https://"));
        assertTrue("页面必须加载运行时配置 config.js（后端地址）", html.contains("config.js"));

        // config.js 是部署期改后端地址的入口；它必须在产物根，且内容来自 public/。
        Path config = BUNDLE.resolve("config.js");
        assertTrue("产物里缺少 config.js（改后端地址要用它）：" + config, Files.isRegularFile(config));
        assertTrue("config.js 必须提供 window.__GM_API_BASE__",
                Files.readString(config, StandardCharsets.UTF_8).contains("__GM_API_BASE__"));
    }

    @Test
    public void 编译产物里的前端资源与生成目录一致() throws IOException {
        assertEquals("target/classes 与 target/dist 不一致（多出的是上一版残留，会被打进 jar）："
                        + "删掉 gm-web/target/classes 再构建（或 mvn clean）",
                relativeFiles(BUNDLE), siteFilesInClasses());
    }

    @Test
    public void 资源里没有node_modules() {
        assertFalse("资源目录里不该出现 node_modules（那是构建机的依赖，不进产物）",
                Files.exists(BUNDLE.resolve("node_modules")));
    }

    private static List<String> siteFilesInClasses() throws IOException {
        return relativeFiles(CLASSES).stream()
                .filter(path -> !path.startsWith("META-INF/"))
                .toList();
    }

    private static List<String> relativeFiles(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (var walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                    .map(path -> root.relativize(path).toString().replace('\\', '/'))
                    .sorted()
                    .toList();
        }
    }
}
