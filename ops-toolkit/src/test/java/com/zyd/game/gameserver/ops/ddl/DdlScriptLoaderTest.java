package com.zyd.game.gameserver.ops.ddl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * {@link DdlScriptLoader} 的读取顺序与空目录拒绝。
 *
 * <h2>为什么目录顺序要钉</h2>
 * 加列脚本常有先后依赖（先加列、再加索引）。文件名升序与 {@code game-platform/db/schema/}
 * 的约定一致；顺序不稳定会让「同一批脚本两次运行结果不同」，而 DDL 不能撤回。
 *
 * <h2>敏感性（1:1）</h2>
 * 去掉目录排序（用 {@code Files.list} 的自然顺序）→ {@link #directoryScriptsAreSortedByFileName()} 红
 * （在小文件数下可能偶发通过，所以用例用「逆序创建」并断言完整顺序）。
 */
public class DdlScriptLoaderTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void singleFileIsLoadedWithItsName() throws IOException {
        Path file = folder.newFile("05-resource.schema.sql").toPath();
        Files.write(file, "SELECT 1;".getBytes(StandardCharsets.UTF_8));

        List<DdlScript> scripts = DdlScriptLoader.load(file);

        assertEquals(1, scripts.size());
        assertEquals("05-resource.schema.sql", scripts.get(0).name());
        assertEquals("SELECT 1;", scripts.get(0).text());
        assertEquals("目标库来自文件名", "resource", scripts.get(0).target());
    }

    @Test
    public void directoryScriptsAreSortedByFileName() throws IOException {
        // 逆序创建：文件系统的自然顺序通常就是创建顺序，不排序时会得到 20/10/05
        folder.newFile("20-user_z.schema.sql");
        folder.newFile("10-platform_warzone.schema.sql");
        folder.newFile("05-resource.schema.sql");
        folder.newFile("README.md");

        List<DdlScript> scripts = DdlScriptLoader.load(folder.getRoot().toPath());

        assertEquals("只取 *.sql 且按文件名升序",
                List.of("05-resource.schema.sql", "10-platform_warzone.schema.sql", "20-user_z.schema.sql"),
                List.of(scripts.get(0).name(), scripts.get(1).name(), scripts.get(2).name()));
    }

    /** 文件名不符合 {@code <NN>-<target>.<kind>.sql} 时必须失败（否则目标库无从判断）。 */
    @Test
    public void malformedFileNameIsRejected() throws IOException {
        Path bad = folder.newFile("add-column.sql").toPath();
        Files.write(bad, "SELECT 1;".getBytes(StandardCharsets.UTF_8));

        try {
            DdlScriptLoader.load(bad);
            fail("文件名缺序号/目标/种类必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("add-column.sql"));
        }
    }

    @Test
    public void directoryWithoutSqlIsRejected() throws IOException {
        folder.newFile("README.md");

        try {
            DdlScriptLoader.load(folder.getRoot().toPath());
            fail("目录里没有 *.sql 必须报错（静默 0 个脚本会被读成「已建好」）");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("*.sql"));
        }
    }

    @Test
    public void missingPathIsRejected() {
        try {
            DdlScriptLoader.load(folder.getRoot().toPath().resolve("nope.sql"));
            fail("路径不存在必须报错");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("nope.sql"));
        }
    }
}
