package com.zyd.game.config.export;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <b>前端构建接入 Maven 的守卫</b>：产物不再提交进仓库，由 frontend-maven-plugin 在
 * {@code generate-resources} 阶段生成到 {@code target/generated-resources/studio}，
 * 再由 resources 复制进 {@code target/classes/studio}（classpath 的 {@code /studio/}）。
 *
 * <p>守卫的是链路接对了：
 * <ul>
 * <li>产物真实生成且引用 {@code /studio/assets/} 下的本地资源、不引 CDN；</li>
 * <li>classpath 输出（target/classes/studio）与生成目录完全一致 —— Maven 只复制不删除，
 * 改名或删文件后旧文件会残留并被打进 jar（实测踩过）；</li>
 * <li>没有把 node_modules 带进产物。</li>
 * </ul>
 */
public class StudioBundleTest {

    private static final Path MODULE = Path.of("").toAbsolutePath();

    private static final Path BUNDLE = MODULE.resolve("target/generated-resources/studio");

    private static final Path CLASSES = MODULE.resolve("target/classes/studio");

    @Test
    public void 产物存在且引用本地资源() throws IOException {
        Path index = BUNDLE.resolve("index.html");
        assertTrue("前端产物缺失：" + index + "（应先执行 mvn generate-resources / npm run build）",
                Files.isRegularFile(index));

        String html = Files.readString(index, StandardCharsets.UTF_8);
        assertTrue("产物必须引用 /studio/assets/ 下的构建资源：" + html, html.contains("/studio/assets/"));
        assertTrue("产物不允许引 CDN（离线机器上会变成白页）",
                !html.contains("http://") && !html.contains("https://"));
    }

    /**
     * <b>Maven 只复制资源、不删除</b>：前端产物改名或删文件后，旧文件会留在
     * {@code target/classes/studio} 里，最终进 jar —— 我实测过：
     * 删掉 {@code pico.min.css} / {@code tabler.min.css} 之后，jar 里它们还在。
     *
     * <p>判据：编译产物里的资源集合必须与生成目录完全一致。
     * 修法：删 {@code config-export/target/classes/studio}（或 {@code mvn clean}）再构建。
     */
    @Test
    public void 编译产物里的资源与生成目录一致() throws IOException {
        assertEquals("target/classes/studio 与生成目录不一致（多出的是上一版残留，会被打进 jar）："
                        + "删掉 config-export/target/classes/studio 再构建",
                relativeFiles(BUNDLE), relativeFiles(CLASSES));
    }

    @Test
    public void 资源里没有node_modules() {
        assertFalse("资源目录里不该出现 node_modules（那是构建机的依赖，不进产物）",
                Files.exists(BUNDLE.resolve("node_modules")));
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
