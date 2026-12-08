package com.zyd.game.config.export;

import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * <b>studio 的 Luban 后端</b>：目录识别、扫描、导出与差异。
 *
 * <p>导出用例依赖外部 Luban（不随仓库提交），所以用 {@code LUBAN_EXE} 环境变量开关：
 * 没配就跳过。跳过是明确的（JUnit 会记 skipped），不是「静默当成通过」。
 */
public class LubanStudioServiceTest {

    /** 仓库里的 Luban 工程（相对 config-export 模块目录）。 */
    private static final Path LUBAN_DIR = Path.of("..", "..", "export", "luban");

    /** 旧的描述符目录（已下线，用于断言「它不再被当成工程」）。 */
    private static final Path LEGACY_DIR = Path.of("..", "..", "export", "物品");

    @Test
    public void picksLubanBackendForLubanProject() {
        assertTrue(StudioBackends.forRoot(LUBAN_DIR) instanceof LubanStudioService);
        assertTrue(StudioBackends.forRoot(LEGACY_DIR) instanceof LubanStudioService);
        assertFalse("旧描述符目录不再是一个工程",
                StudioBackends.isLubanProject(LEGACY_DIR));
    }

    @Test
    public void scanListsDataTables() throws IOException {
        List<StudioReport.WorkbookItem> items = new LubanStudioService().scan(LUBAN_DIR);
        List<String> tables = items.stream().map(StudioReport.WorkbookItem::tableName).toList();
        assertTrue("应该扫到 currency：" + tables, tables.contains("currency"));
        assertTrue("应该扫到 stuff：" + tables, tables.contains("stuff"));
    }

    @Test
    public void exportsAndReportsDeltas() throws IOException {
        String lubanExe = System.getenv("LUBAN_EXE");
        Assume.assumeTrue("没有配置 LUBAN_EXE，跳过依赖外部工具的导出用例", 
                lubanExe != null && Files.isRegularFile(Path.of(lubanExe)));

        Path out = Files.createTempDirectory("luban-studio-out-");
        LubanStudioService service = new LubanStudioService(Path.of(lubanExe));
        List<StudioReport.WorkbookItem> items = service.scan(LUBAN_DIR);

        // 第一次导出：旧目录是空的，全部算新增。
        StudioReport.ExportReport first = service.export(List.of(items.get(0).descriptor()), out);
        assertEquals(2, first.entries().size());
        assertTrue(Files.isRegularFile(out.resolve("manifest.jsonl")));

        // 第二次导出：内容没变，差异必须全为 0。
        StudioReport.ExportReport second = service.export(List.of(items.get(0).descriptor()), out);
        for (StudioReport.TableDelta delta : second.deltas()) {
            assertEquals("重复导出不应该有差异：" + delta, 0, delta.added());
            assertEquals("重复导出不应该有差异：" + delta, 0, delta.removed());
            assertTrue("重复导出不应该有变化：" + delta, !delta.changed());
        }
    }

    @Test
    public void checkReportsSuccessWithoutWritingProduct() throws IOException {
        String lubanExe = System.getenv("LUBAN_EXE");
        Assume.assumeTrue("没有配置 LUBAN_EXE，跳过依赖外部工具的校验用例",
                lubanExe != null && Files.isRegularFile(Path.of(lubanExe)));

        LubanStudioService service = new LubanStudioService(Path.of(lubanExe));
        List<StudioReport.WorkbookItem> items = service.scan(LUBAN_DIR);
        StudioReport.CheckReport report = service.check(List.of(items.get(0).descriptor()));
        assertTrue("真实工程应该校验通过：" + report.workbooks(), report.ok());
        assertEquals(0, report.errorCount());
    }
}
