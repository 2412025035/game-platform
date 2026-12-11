package com.zyd.game.gameserver.constant;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * <b>「时间」只有一套实现</b>（2026-11-12 用户口径：统一修改、只保留一个版本）。
 *
 * <h2>它守的是什么</h2>
 * 同一套口径在仓库里曾经存在多份：
 * <ul>
 *   <li>{@code TimeScope}：自有 {@code com.zyd.game.gameserver.constant.TimeScope}
 *       与外部工程的同名类（常量集与日志出口都不同，而平台里两处各导入一份 ——
 *       于是「服务器日」取决于调用点导入了哪一份）；</li>
 *   <li>{@code time} / {@code timev2}：外部工程里两代时间表达式。平台侧只保留
 *       {@code com.zyd.game.misc.time} 这一套（参数表 + 键 + 提供者），
 *       <b>不再</b>从外部包导入任何时间类型。</li>
 * </ul>
 * 这类重复不会编译失败、也不会报错，只会让"同一个时间点算出来的结果取决于哪一行 import"。
 * 所以用一条用例把"只有一套"变成可执行断言。
 *
 * <h2>判据</h2>
 * 扫描 {@code mainserver/src/main/java}：
 * <ol>
 *   <li>不出现外部工程时间包的 import（三种形态见 {@code FORBIDDEN_IMPORTS}）；</li>
 *   <li>只有一个文件声明 {@code TimeScope} 类型（就是 {@link TimeScope} 自己）。</li>
 * </ol>
 *
 * <h2>失效条件</h2>
 * 外部公共库彻底退出依赖树后，第 1 条永远不会命中 —— 那时可以删掉本用例的
 * 第 1 条断言，只留「只有一个 TimeScope」这条（它对自有代码长期有效）。
 * <b>不要</b>因为「以后不会命中」就整类删掉：第二条防的是自有代码里再长出一个 TimeScope 副本。
 *
 * <h2>敏感性（1:1）</h2>
 * 在任意 mainserver 源文件里加一行外部时间包的 import
 * → 本用例报出文件名与行号；删掉即绿。
 */
public class SingleTimeImplementationTest {

    /** 外部包里的时间类型；平台侧一律用自有实现。 */
    private static final String[] FORBIDDEN_IMPORTS = {
            "import com.legacy.game.pjc5.misc.time.",
            "import com.legacy.game.pjc5.misc.timev2.",
            "import com.legacy.game.pjc5.misc.util.TimeScope",
    };

    @Test
    public void noLegacyTimeTypesAreImported() throws IOException {
        List<String> violations = new ArrayList<String>();
        for (Path source : mainSources()) {
            List<String> lines = Files.readAllLines(source, StandardCharsets.UTF_8);
            for (int index = 0; index < lines.size(); index++) {
                String line = lines.get(index);
                for (String forbidden : FORBIDDEN_IMPORTS) {
                    if (line.contains(forbidden)) {
                        violations.add(source.getFileName() + ":" + (index + 1) + "  " + line.trim());
                    }
                }
            }
        }
        if (!violations.isEmpty()) {
            fail("平台侧只保留一套时间实现（自有 TimeScope + com.zyd.game.misc.time），"
                    + "但发现仍从外部包导入：\n" + String.join("\n", violations));
        }
    }

    @Test
    public void onlyOneTimeScopeTypeIsDeclared() throws IOException {
        List<String> declarations = new ArrayList<String>();
        for (Path source : mainSources()) {
            List<String> lines = Files.readAllLines(source, StandardCharsets.UTF_8);
            for (int index = 0; index < lines.size(); index++) {
                String line = lines.get(index).trim();
                if (line.startsWith("public enum TimeScope")
                        || line.startsWith("enum TimeScope")
                        || line.startsWith("public class TimeScope")
                        || line.startsWith("class TimeScope")
                        || line.startsWith("public interface TimeScope")
                        || line.startsWith("interface TimeScope")) {
                    declarations.add(source.getFileName() + ":" + (index + 1));
                }
            }
        }
        assertTrue("TimeScope 只允许有一份实现，实际声明处：" + declarations, declarations.size() == 1);
        assertTrue("那一份必须是 com.zyd.game.gameserver.constant.TimeScope，实际：" + declarations,
                declarations.get(0).startsWith("TimeScope.java:"));
    }

    /**
     * 源根目录：用例既可能从 {@code game-platform/} 跑（IDE、手工 java），也可能从
     * {@code game-platform/mainserver/} 跑（Maven 模块目录）。只认一种的结果是另一种下整类被跳过，
     * 而那种现象看起来像"全绿"。
     */
    private static List<Path> mainSources() throws IOException {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = new ArrayList<Path>();
        candidates.add(cwd.resolve("mainserver").resolve("src").resolve("main").resolve("java"));
        candidates.add(cwd.resolve("src").resolve("main").resolve("java"));
        for (Path candidate : candidates) {
            Path normalized = candidate.normalize();
            if (Files.isDirectory(normalized)) {
                List<Path> sources = new ArrayList<Path>();
                try (Stream<Path> stream = Files.walk(normalized)) {
                    stream.filter(path -> path.toString().endsWith(".java")).forEach(sources::add);
                }
                if (!sources.isEmpty()) {
                    return sources;
                }
            }
        }
        throw new IllegalStateException("找不到 mainserver 的源根，试过：" + candidates);
    }
}
