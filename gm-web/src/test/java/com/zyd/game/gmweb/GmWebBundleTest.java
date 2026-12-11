package com.zyd.game.gmweb;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Assume;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <b>前端产物与源码同步的守卫</b>：改了 {@code frontend/src} 却没重新 {@code npm run build}，这里红。
 *
 * <p><b>为什么需要它</b>：{@code dist/} 是<b>提交进仓库</b>的：部署机不装 node，
 * 而这份产物要直接交给静态托管 / nginx。代价是「改源码忘了构建」会静默发生 ——
 * 浏览器拿到的是旧页面，而所有其它用例都是绿的。git 检出会重置 mtime，所以按<b>内容哈希</b>判断。
 *
 * <p><b>哈希口径与 {@code frontend/vite.config.mjs} 的 buildInfo 插件一致</b>
 * （2026-11-30 前后端拆分时从后端模块迁来）：参与文件 {@code package.json} /
 * {@code package-lock.json} / {@code vite.config.mjs} / {@code index.html} +
 * {@code src/} 与 {@code public/} 下全部文件；每项「POSIX 相对路径 + \n + 文件 sha256 + \n」，
 * 按路径排序后整体 sha256。与 {@code config-export} 的 {@code StudioBundleTest} 是同一套算法
 * （两个模块各一份：测试代码不跨模块共享，改口径必须两处一起改）。
 */
public class GmWebBundleTest {

    private static final Path MODULE = Path.of("").toAbsolutePath();

    private static final Path FRONTEND = MODULE.resolve("frontend");

    private static final Path BUNDLE = MODULE.resolve("dist");

    @Test
    public void 产物存在且引用本地资源() throws IOException {
        Assume.assumeTrue("没有 frontend/（源码分发包？）：跳过前端守卫", Files.isDirectory(FRONTEND));

        Path index = BUNDLE.resolve("index.html");
        assertTrue("前端产物缺失：" + index + "（跑 npm run build）", Files.isRegularFile(index));

        String html = Files.readString(index, StandardCharsets.UTF_8);
        assertTrue("产物必须引用 /assets/ 下的构建资源：" + html, html.contains("/assets/"));
        assertFalse("产物不允许引 CDN（离线机器上会变成白页）",
                html.contains("http://") || html.contains("https://"));
        assertTrue("页面必须加载运行时配置 config.js（后端地址）", html.contains("config.js"));
    }

    @Test
    public void 源码哈希与构建时一致() throws IOException {
        Assume.assumeTrue("没有 frontend/（源码分发包？）：跳过前端守卫", Files.isDirectory(FRONTEND));

        Path info = BUNDLE.resolve("build-info.json");
        assertTrue("缺少 build-info.json（它由 npm run build 生成）：" + info, Files.isRegularFile(info));
        String text = Files.readString(info, StandardCharsets.UTF_8);
        Matcher matcher = Pattern.compile("\"sourcesHash\"\\s*:\\s*\"([0-9a-f]{64})\"").matcher(text);
        assertTrue("build-info.json 里没有 sourcesHash：" + text, matcher.find());

        assertEquals("改了 frontend/src（或 package.json / vite.config / index.html / public/）"
                        + "但没重新构建：在 game-platform/gm-web/frontend 下跑 npm run build 再提交 dist",
                matcher.group(1), sourcesHash(FRONTEND));
    }

    @Test
    public void 运行时配置随产物发布() throws IOException {
        Assume.assumeTrue("没有 frontend/（源码分发包？）：跳过前端守卫", Files.isDirectory(FRONTEND));

        // config.js 是部署期改后端地址的入口；它必须在 dist 根，且内容来自 public/。
        Path config = BUNDLE.resolve("config.js");
        assertTrue("dist 里缺少 config.js（改后端地址要用它）：" + config, Files.isRegularFile(config));
        assertTrue("config.js 必须提供 window.__GM_API_BASE__",
                Files.readString(config, StandardCharsets.UTF_8).contains("__GM_API_BASE__"));
    }

    @Test
    public void 资源里没有node_modules() {
        assertFalse("资源目录里不该出现 node_modules（那是构建机的依赖，不进仓库）",
                Files.exists(BUNDLE.resolve("node_modules")));
    }

    // ------------------------------------------------------------------ 与 vite 插件同口径的哈希

    static String sourcesHash(Path root) throws IOException {
        List<Path> files = new ArrayList<>();
        for (String name : List.of("package.json", "package-lock.json", "vite.config.mjs", "index.html")) {
            Path file = root.resolve(name);
            if (Files.isRegularFile(file)) {
                files.add(file);
            }
        }
        for (String dir : List.of("src", "public")) {
            Path base = root.resolve(dir);
            if (!Files.isDirectory(base)) {
                continue;
            }
            try (var walk = Files.walk(base)) {
                walk.filter(Files::isRegularFile).forEach(files::add);
            }
        }

        List<String[]> entries = new ArrayList<>(files.size());
        for (Path file : files) {
            String relative = root.relativize(file).toString().replace('\\', '/');
            entries.add(new String[] {relative, sha256(Files.readAllBytes(file))});
        }
        entries.sort(Comparator.comparing(entry -> entry[0]));

        MessageDigest outer = sha256();
        for (String[] entry : entries) {
            outer.update((entry[0] + "\n" + entry[1] + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return HexFormat.of().formatHex(outer.digest());
    }

    private static String sha256(byte[] bytes) {
        return HexFormat.of().formatHex(sha256().digest(bytes));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("运行时缺少 SHA-256", e);
        }
    }
}
