package com.zyd.game.config.export;

import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link ConfigStudioService} 的三步：扫描描述符、校验一批工作簿、导出并给差异摘要。
 *
 * <p>扫描只读描述符 XML（不碰 xlsx），所以这里的扫描用例不需要真实工作簿；
 * 校验与导出注入 {@link SheetSource} 替身，避免在用例里维护二进制测试数据。
 *
 * <p><b>为什么要测「一次多个工作簿」</b>：这是界面相对命令行的唯一新能力，
 * 也是清单合并的入口 —— 只测单个工作簿会让「后一次覆盖前一次清单」这个坑漏过去
 * （见 {@link ConfigExporterMultiTest}）。
 */
public class ConfigStudioServiceTest {

    private Path root;

    @After
    public void cleanup() throws IOException {
        if (root != null && Files.exists(root)) {
            try (var paths = Files.walk(root)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static final String CURRENCY_DESCRIPTOR = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Table name="item.currency" workbook="currency.xlsx">
              <Sheet name="基础货币" table="currency" labelRow="1" dataStartRow="3">
                <Field name="id"   column="编号" type="int" key="true"/>
                <Field name="name" column="名字" type="string:..32"/>
              </Sheet>
            </Table>
            """;

    private static final String STUFF_DESCRIPTOR = """
            <?xml version="1.0" encoding="UTF-8"?>
            <Table name="item.stuff" workbook="stuff.xlsx">
              <Sheet name="材料" table="stuff" labelRow="1" dataStartRow="3">
                <Field name="id"   column="编号" type="int" key="true"/>
                <Field name="name" column="名字" type="string:..32"/>
              </Sheet>
            </Table>
            """;

    /** 描述符目录 + 两个描述符（工作簿不存在，扫描不读它）。 */
    private Path descriptorRoot() throws IOException {
        root = Files.createTempDirectory("studio");
        Path item = Files.createDirectories(root.resolve("item"));
        Files.writeString(item.resolve("currency.table.xml"), CURRENCY_DESCRIPTOR, StandardCharsets.UTF_8);
        Files.writeString(item.resolve("stuff.table.xml"), STUFF_DESCRIPTOR, StandardCharsets.UTF_8);
        return root;
    }

    private static SheetGrid currencyGrid(String[]... rows) {
        return TestDescriptors.table("基础货币", new String[]{"编号", "名字"}, rows);
    }

    private static SheetGrid stuffGrid(String[]... rows) {
        return TestDescriptors.table("材料", new String[]{"编号", "名字"}, rows);
    }

    /** 按工作簿文件名分派网格：同一份替身同时服务两个描述符。 */
    private static SheetSource sourceByWorkbook(SheetGrid currency, SheetGrid stuff) {
        return workbook -> workbook.getFileName().toString().startsWith("currency")
                ? List.of(currency) : List.of(stuff);
    }

    @Test
    public void 扫描列出所有描述符及其产物() throws IOException {
        Path root = descriptorRoot();

        List<ConfigStudioService.WorkbookItem> items = new ConfigStudioService().scan(root);

        assertEquals(2, items.size());
        assertEquals("item.currency", items.get(0).tableName());
        assertTrue(items.get(0).workbook().toString(), items.get(0).workbook().endsWith("currency.xlsx"));
        assertEquals(List.of("currency"), items.get(0).products());
        assertEquals(List.of("stuff"), items.get(1).products());
    }

    @Test
    public void 扫描一个没有描述符的目录返回空而不是报错() throws IOException {
        root = Files.createTempDirectory("studio-empty");

        assertTrue(new ConfigStudioService().scan(root).isEmpty());
    }

    @Test
    public void 校验汇总两个工作簿的问题() throws IOException {
        Path root = descriptorRoot();
        Path currency = root.resolve("item/currency.table.xml");
        Path stuff = root.resolve("item/stuff.table.xml");
        // 两个工作簿各有一处错：编号填了非数字。
        ConfigStudioService service = new ConfigStudioService(
                sourceByWorkbook(currencyGrid(new String[]{"abc", "铜钱"}),
                        stuffGrid(new String[]{"xyz", "牧草"})));

        ConfigStudioService.CheckReport report = service.check(List.of(currency, stuff));

        assertFalse(report.ok());
        assertEquals("两个工作簿的错误都要报出来", 2, report.errorCount());
        assertEquals(2, report.workbooks().size());
        assertEquals(1, report.workbooks().get(0).errors().size());
        assertEquals(1, report.workbooks().get(1).errors().size());
    }

    @Test
    public void 导出给出每张表的行数与增删() throws IOException {
        Path root = descriptorRoot();
        Path currency = root.resolve("item/currency.table.xml");
        Path stuff = root.resolve("item/stuff.table.xml");
        Path outDir = Files.createDirectories(root.resolve("out"));
        ConfigStudioService service = new ConfigStudioService(
                sourceByWorkbook(currencyGrid(new String[]{"1101001", "铜钱"}),
                        stuffGrid(new String[]{"2500001", "牧草"})));

        ConfigStudioService.ExportReport first = service.export(List.of(currency, stuff), outDir);

        assertEquals("两张表都是新增", 2, first.result().changedTables().size());
        assertEquals(2, first.deltas().size());
        assertEquals(1, first.deltas().get(0).newRows());

        // 第二次：currency 加一行、stuff 不变。
        ConfigStudioService.ExportReport second = new ConfigStudioService(
                sourceByWorkbook(currencyGrid(new String[]{"1101001", "铜钱"}, new String[]{"1101002", "银两"}),
                        stuffGrid(new String[]{"2500001", "牧草"})))
                .export(List.of(currency, stuff), outDir);

        assertEquals(List.of("currency"), second.result().changedTables());
        ConfigStudioService.TableDelta currencyDelta = second.deltas().stream()
                .filter(delta -> delta.table().equals("currency")).findFirst().orElseThrow();
        assertEquals(1, currencyDelta.oldRows());
        assertEquals(2, currencyDelta.newRows());
        assertEquals(1, currencyDelta.added());
        assertEquals(0, currencyDelta.removed());

        ConfigStudioService.TableDelta stuffDelta = second.deltas().stream()
                .filter(delta -> delta.table().equals("stuff")).findFirst().orElseThrow();
        assertFalse("没变的表不该报「已变」", stuffDelta.changed());
    }

    @Test
    public void 有错误时一个文件都不写() throws IOException {
        Path root = descriptorRoot();
        Path currency = root.resolve("item/currency.table.xml");
        Path outDir = Files.createDirectories(root.resolve("out"));
        ConfigStudioService service = new ConfigStudioService(
                sourceByWorkbook(currencyGrid(new String[]{"abc", "铜钱"}), stuffGrid()));

        try {
            service.export(List.of(currency), outDir);
            fail("有错误时必须拒绝导出");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("拒绝导出"));
        }
        assertFalse(Files.exists(outDir.resolve("currency.jsonl")));
        assertFalse(Files.exists(outDir.resolve(ManifestWriter.FILE_NAME)));
    }

    @Test
    public void 没选工作簿时报错而不是静默成功() throws IOException {
        try {
            new ConfigStudioService().check(List.of());
            fail("没选工作簿时必须报错");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("没有选中"));
        }
    }
}
