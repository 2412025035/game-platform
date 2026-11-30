package com.zyd.game.config.export;

import org.junit.Assume;
import org.junit.Test;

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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * <b>前端产物与源码同步的守卫</b>：改了 {@code frontend/src} 却没重新 {@code npm run build}，这里红。
 *
 * <h2>为什么需要它</h2>
 * 构建产物（{@code src/main/resources/studio/}）是<b>提交进仓库</b>的：策划机器没有 node，
 * {@code mvn install} 也不能依赖 node。代价是「改源码忘了构建」会静默发生 ——
 * 服务端吐的是旧页面，而所有其它用例都是绿的。git 的 mtime 在检出后会重置，
 * 按时间戳判断不可靠，所以按<b>内容哈希</b>判断。
 *
 * <h2>哈希口径必须与 {@code frontend/vite.config.mjs} 里的 buildInfo 插件一致</h2>
 * 参与文件：{@code package.json} / {@code package-lock.json} / {@code vite.config.mjs} /
 * {@code index.html} + {@code src/} 下全部文件；
 * 每个文件取「POSIX 相对路径 + \n + 文件字节 sha256 + \n」，按路径排序后整体 sha256。
 * 两边都改了才算一致 —— 改一处必须同步改另一处（改错的表现是本用例红，不是静默通过）。
 */
public class StudioBundleTest {

    private static final Path MODULE = Path.of("").toAbsolutePath();

    private static final Path FRONTEND = MODULE.resolve("frontend");

    private static final Path BUNDLE = MODULE.resolve("src/main/resources/studio");

    @Test
    public void 产物存在且引用本地资源() throws IOException {
        Assume.assumeTrue("没有 frontend/ 目录（源码分发包？）：跳过前端守卫", Files.isDirectory(FRONTEND));

        Path index = BUNDLE.resolve("index.html");
        assertTrue("前端产物缺失：" + index + "（跑 npm run build）", Files.isRegularFile(index));

        String html = Files.readString(index, StandardCharsets.UTF_8);
        assertTrue("产物必须引用 /studio/assets/ 下的构建资源：" + html, html.contains("/studio/assets/"));
        assertTrue("产物不允许引 CDN（离线机器上会变成白页）",
                !html.contains("http://") && !html.contains("https://"));
    }

    @Test
    public void 源码哈希与构建时一致() throws IOException {
        Assume.assumeTrue("没有 frontend/ 目录（源码分发包？）：跳过前端守卫", Files.isDirectory(FRONTEND));

        Path info = BUNDLE.resolve("build-info.json");
        assertTrue("缺少 build-info.json（它由 npm run build 生成）：" + info, Files.isRegularFile(info));
        String text = Files.readString(info, StandardCharsets.UTF_8);
        Matcher matcher = Pattern.compile("\"sourcesHash\"\\s*:\\s*\"([0-9a-f]{64})\"").matcher(text);
        assertTrue("build-info.json 里没有 sourcesHash：" + text, matcher.find());
        String built = matcher.group(1);

        assertEquals("改了 frontend/src（或 package.json / vite.config / index.html）但没重新构建："
                        + "在 platform/config-export/frontend 下跑 npm run build 再提交产物",
                built, sourcesHash(FRONTEND));
    }

    @Test
    public void 构建产物里没有把node_modules打进来() {
        Assume.assumeTrue(Files.isDirectory(BUNDLE));

        assertTrue("资源目录里不该出现 node_modules（那是构建机的依赖，不进仓库）",
                !Files.exists(BUNDLE.resolve("node_modules")));
    }

    /**
     * <b>Maven 只复制资源、不删除</b>：前端重新构建后文件名会变（内容哈希），
     * 旧文件会留在 {@code target/classes/studio} 里，最终进 jar —— 我实测过：
     * 删掉 {@code pico.min.css} / {@code tabler.min.css} 之后，jar 里它们还在。
     *
     * <p>判据：编译产物里的资源集合必须与源码资源目录完全一致。
     * 修法：删 {@code config-export/target/classes/studio}（或 {@code mvn clean}）再构建。
     */
    @Test
    public void 编译产物里的资源与源码一致() throws IOException {
        Path classes = MODULE.resolve("target/classes/studio");
        Assume.assumeTrue("没跑过 process-resources（target/classes 不存在）：跳过",
                Files.isDirectory(classes));

        assertEquals("target/classes/studio 与源码资源不一致（多出的是上一版残留，会被打进 jar）："
                        + "删掉 config-export/target/classes/studio 再构建",
                relativeFiles(BUNDLE), relativeFiles(classes));
    }

    private static List<String> relativeFiles(Path root) throws IOException {
        try (var walk = Files.walk(root)) {
            return walk.filter(Files::isRegularFile)
                    .map(path -> root.relativize(path).toString().replace('\\', '/'))
                    .sorted()
                    .toList();
        }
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

    private static String sha256(byte[] bytes) {
        MessageDigest digest = sha256();
        return HexFormat.of().formatHex(digest.digest(bytes));
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("运行时缺少 SHA-256", e);
        }
    }
}
