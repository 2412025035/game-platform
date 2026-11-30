package com.zyd.game.gm;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * <b>前端产物与源码同步的守卫</b>：改了 {@code frontend/src} 却没重新 {@code npm run build}，这里红。
 *
 * <h2>为什么需要它</h2>
 * 构建产物（{@code src/main/resources/static/}）是<b>提交进仓库</b>的：部署机不装 node，
 * {@code mvn install} 也不能依赖 node。代价是「改源码忘了构建」会静默发生 ——
 * 浏览器拿到的是旧页面，而所有其它用例都是绿的。git 检出会重置 mtime，所以按<b>内容哈希</b>判断。
 *
 * <h2>哈希口径与 {@code frontend/vite.config.mjs} 的 buildInfo 插件一致</h2>
 * 参与文件：{@code package.json} / {@code package-lock.json} / {@code vite.config.mjs} /
 * {@code index.html} + {@code src/} 下全部文件；每项「POSIX 相对路径 + \n + 文件 sha256 + \n」，
 * 按路径排序后整体 sha256。与 {@code config-export} 的 {@code StudioBundleTest} 是同一套算法
 * （两个模块各一份：测试代码不跨模块共享，改口径必须两处一起改）。
 */
class GmBundleTest {

    private static final Path MODULE = Path.of("").toAbsolutePath();

    private static final Path FRONTEND = MODULE.resolve("frontend");

    private static final Path BUNDLE = MODULE.resolve("src/main/resources/static");

    @Test
    void 产物存在且引用本地资源() throws IOException {
        Assumptions.assumeTrue(Files.isDirectory(FRONTEND), "没有 frontend/（源码分发包？）：跳过前端守卫");

        Path index = BUNDLE.resolve("index.html");
        assertTrue(Files.isRegularFile(index), "前端产物缺失：" + index + "（跑 npm run build）");

        String html = Files.readString(index, StandardCharsets.UTF_8);
        assertTrue(html.contains("/assets/"), "产物必须引用 /assets/ 下的构建资源：" + html);
        assertFalse(html.contains("http://") || html.contains("https://"),
                "产物不允许引 CDN（离线机器上会变成白页）");
    }

    @Test
    void 源码哈希与构建时一致() throws IOException {
        Assumptions.assumeTrue(Files.isDirectory(FRONTEND), "没有 frontend/（源码分发包？）：跳过前端守卫");

        Path info = BUNDLE.resolve("build-info.json");
        assertTrue(Files.isRegularFile(info), "缺少 build-info.json（它由 npm run build 生成）：" + info);
        String text = Files.readString(info, StandardCharsets.UTF_8);
        Matcher matcher = Pattern.compile("\"sourcesHash\"\\s*:\\s*\"([0-9a-f]{64})\"").matcher(text);
        assertTrue(matcher.find(), "build-info.json 里没有 sourcesHash：" + text);

        assertEquals(matcher.group(1), sourcesHash(FRONTEND),
                "改了 frontend/src（或 package.json / vite.config / index.html）但没重新构建："
                        + "在 platform/gm/frontend 下跑 npm run build 再提交产物");
    }

    /**
     * <b>Maven 只复制资源、不删除</b>：前端重新构建后文件名会变（内容哈希），旧文件会留在
     * {@code target/classes/static} 里并被打进 jar。修法：删 {@code target/classes/static} 再构建。
     */
    @Test
    void 编译产物里的资源与源码一致() throws IOException {
        Path classes = MODULE.resolve("target/classes/static");
        Assumptions.assumeTrue(Files.isDirectory(classes), "没跑过 process-resources：跳过");

        assertEquals(relativeFiles(BUNDLE), relativeFiles(classes),
                "target/classes/static 与源码资源不一致（多出的是上一版残留，会被打进 jar）："
                        + "删掉 gm/target/classes/static 再构建");
    }

    @Test
    void 资源里没有node_modules() {
        assertFalse(Files.exists(BUNDLE.resolve("node_modules")),
                "资源目录里不该出现 node_modules（那是构建机的依赖，不进仓库）");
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
        try (var walk = Files.walk(root.resolve("src"))) {
            walk.filter(Files::isRegularFile).forEach(files::add);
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

    private static List<String> relativeFiles(Path root) throws IOException {
        try (var walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                    .map(path -> root.relativize(path).toString().replace('\\', '/'))
                    .sorted()
                    .toList();
        }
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
