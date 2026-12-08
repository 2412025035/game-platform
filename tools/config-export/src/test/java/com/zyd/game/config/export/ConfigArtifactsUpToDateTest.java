package com.zyd.game.config.export;

import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * <b>「产物与生成代码是否跟得上 Excel / schema」的守卫</b>。
 *
 * <h2>它守的是什么退化</h2>
 * 改了 Excel 或 {@code Defines/item.xml}，却忘了重新导出 —— 此时：
 * <b>构建全绿、用例全绿、服务照跑</b>，只有线上数据是旧的。
 * 这类漂移靠人记不住，只能靠「重新导一次，和仓库里的逐字节比」。
 *
 * <h2>为什么必须和提交的产物比，而不是「能导出来就算过」</h2>
 * 「能导出来」只能证明 Excel 没写坏；证明不了<b>仓库里那一份是不是它</b>。
 * 所以这里比三样东西：产物 json、{@code manifest.jsonl}、生成的 Java 代码。
 *
 * <h2>依赖外部 Luban</h2>
 * 用例用 {@code LUBAN_EXE} 开关：没配就跳过（JUnit 记为 skipped，不是静默通过）。
 * CI 上应配好它，让这条守卫真的生效。
 */
public class ConfigArtifactsUpToDateTest {

    /** 相对 config-export 模块目录。 */
    private static final Path LUBAN_CONF = Path.of("..", "..", "export", "luban", "luban.conf");
    private static final Path COMMITTED_DATA = Path.of("..", "..", "common_conf", "server");
    private static final Path COMMITTED_CODE =
            Path.of("..", "..", "config-tables", "src", "main", "java", "com", "zyd", "game", "config", "gen");

    @Test
    public void committedArtifactsMatchFreshExport() throws IOException {
        Path luban = lubanOrSkip();
        Path outData = Files.createTempDirectory("fresh-data-");
        Path outCode = Files.createTempDirectory("fresh-code-");

        LubanExportMain.Outcome outcome = LubanExportMain.export(
                luban, LUBAN_CONF.toAbsolutePath().normalize(), "server", outData, outCode);
        assertEquals("重新导出失败：\n" + outcome.output(),
                LubanExportMain.EXIT_OK, outcome.exitCode());

        assertSameTree(COMMITTED_DATA.toAbsolutePath().normalize(), outData);
        assertSameTree(COMMITTED_CODE.toAbsolutePath().normalize(), outCode);
    }

    private static Path lubanOrSkip() {
        String exe = System.getenv("LUBAN_EXE");
        Assume.assumeTrue("没有配置 LUBAN_EXE，跳过「产物是否最新」的守卫",
                exe != null && Files.isRegularFile(Path.of(exe)));
        return Path.of(exe).toAbsolutePath().normalize();
    }

    /**
     * 比较两棵树：文件集合必须一致，每个文件内容逐字节相同。
     *
     * <p>只比 {@code *.json} 与 {@code *.java}：Luban 可能顺手写别的临时文件，
     * 而那些与「产物是否最新」无关。
     */
    private static void assertSameTree(Path expectedRoot, Path actualRoot) throws IOException {
        List<String> expected = relevant(expectedRoot);
        List<String> actual = relevant(actualRoot);
        assertEquals("文件集合不一致（expected=仓库里的，actual=刚导出的）", expected, actual);

        List<String> mismatches = new ArrayList<>();
        for (String relative : expected) {
            byte[] a = Files.readAllBytes(expectedRoot.resolve(relative));
            byte[] b = Files.readAllBytes(actualRoot.resolve(relative));
            if (!java.util.Arrays.equals(a, b)) {
                mismatches.add(relative);
            }
        }
        assertTrue("这些文件与重新导出的结果不一致，说明改了 Excel / schema 但没有重新导出："
                + mismatches, mismatches.isEmpty());
    }

    private static List<String> relevant(Path root) throws IOException {
        TreeSet<String> names = new TreeSet<>();
        try (Stream<Path> stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile)
                    .map(root::relativize)
                    .map(Path::toString)
                    .map(name -> name.replace('\\', '/'))
                    .filter(name -> name.endsWith(".json") || name.endsWith(".java"))
                    .forEach(names::add);
        }
        return List.copyOf(names);
    }
}
