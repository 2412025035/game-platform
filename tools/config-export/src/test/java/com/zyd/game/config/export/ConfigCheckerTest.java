package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;
import com.zyd.game.config.schema.SheetDescriptor;
import com.zyd.game.config.schema.TableDescriptor;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * {@link ConfigChecker} 的用例：编排顺序与「未声明的 Sheet / 合并单元格」两类策略。
 *
 * <p>用假的 {@link SheetSource} 喂网格，不碰真实 xlsx —— 编排逻辑与「怎么读文件」是两件事。
 */
public class ConfigCheckerTest {

    private static final Path DUMMY = Path.of("test.xlsx");

    /** 假的读取端口：直接返回给定网格。 */
    private static SheetSource source(SheetGrid... grids) {
        return workbook -> List.of(grids);
    }

    private static SheetGrid grid(String sheetName, String[] labels, String[]... data) {
        return TestDescriptors.table(sheetName, labels, data);
    }

    @Test
    public void 通过时没有问题() throws IOException {
        SheetGrid grid = grid("道具", new String[]{"编号", "物品上限"},
                new String[]{"1", "99"});
        TableDescriptor table = new TableDescriptor("item.prop", "test.xlsx", List.of(
                TestDescriptors.sheet("道具", "prop",
                        TestDescriptors.key("id", "编号", "int:>0"),
                        TestDescriptors.field("limit", "物品上限", "int:>=0"))));

        ConfigChecker.Result result = ConfigChecker.check(table, DUMMY, source(grid));

        assertEquals(result.problems().toString(), 0, result.problems().size());
        assertTrue(result.ok());
        assertNotNull(result.grid("道具"));
    }

    @Test
    public void 未声明的Sheet被跳过并列出() throws IOException {
        SheetGrid data = grid("道具", new String[]{"编号"}, new String[]{"1"});
        SheetGrid doc = grid("道具使用说明", new String[]{"说明"}, new String[]{"随便写"});
        TableDescriptor table = new TableDescriptor("item.prop", "test.xlsx", List.of(
                TestDescriptors.sheet("道具", "prop", TestDescriptors.key("id", "编号", "int"))));

        ConfigChecker.Result result = ConfigChecker.check(table, DUMMY, source(data, doc));

        assertEquals(List.of("道具使用说明"), result.skippedSheets());
        assertEquals(result.problems().toString(), 0, result.problems().size());
    }

    @Test
    public void 数据区的合并单元格报错() throws IOException {
        SheetGrid grid = new SheetGrid("test.xlsx", "道具",
                TestDescriptors.table("道具", new String[]{"编号", "名字"}, new String[]{"1", "关羽"}).rows(),
                List.of(), List.of(new MergedRegion(3, 3, 1, 2)));
        TableDescriptor table = new TableDescriptor("item.prop", "test.xlsx", List.of(
                TestDescriptors.sheet("道具", "prop",
                        TestDescriptors.key("id", "编号", "int"),
                        TestDescriptors.field("name", "名字", "string"))));

        ConfigChecker.Result result = ConfigChecker.check(table, DUMMY, source(grid));

        assertEquals(1, result.problems().size());
        assertTrue(result.problems().get(0).message(),
                result.problems().get(0).message().contains("数据区有合并单元格"));
    }

    @Test
    public void 表头上方的标题合并被忽略() throws IOException {
        // 标题合并（第 1 行）在 labelRow=2 时无害：它不在数据区，也不盖住列名行。
        List<List<String>> rows = List.of(
                List.of("物品配置表"),
                List.of("编号"),
                List.of(""),
                List.of("1"));
        SheetGrid grid = new SheetGrid("test.xlsx", "道具", rows, List.of(),
                List.of(new MergedRegion(1, 1, 1, 3)));
        TableDescriptor table = new TableDescriptor("item.prop", "test.xlsx", List.of(
                new SheetDescriptor("道具", "prop", 2, 4,
                        List.of(TestDescriptors.key("id", "编号", "int")))));

        ConfigChecker.Result result = ConfigChecker.check(table, DUMMY, source(grid));

        assertEquals(result.problems().toString(), 0, result.problems().size());
    }

    @Test
    public void 单表问题与跨表问题都汇总() throws IOException {
        SheetGrid hero = grid("hero", new String[]{"编号"},
                new String[]{"1"});
        SheetGrid level = grid("heroLevel", new String[]{"武将", "等级"},
                new String[]{"1", "0"},
                new String[]{"999", "1"});
        TableDescriptor table = new TableDescriptor("hero", "test.xlsx", List.of(
                TestDescriptors.sheet("hero", TestDescriptors.key("id", "编号", "int")),
                TestDescriptors.sheet("heroLevel",
                        TestDescriptors.key("hero", "武将", "ref(hero)!"),
                        TestDescriptors.key("level", "等级", "int:1..200"))));

        ConfigChecker.Result result = ConfigChecker.check(table, DUMMY, source(hero, level));

        String text = result.problems().toString();
        assertFalse(result.ok());
        assertTrue("单表问题（等级 0 越界）：" + text, text.contains("int 1..200"));
        assertTrue("跨表问题（999 不存在）：" + text, text.contains("引用的「hero.编号」不存在"));
    }

    @Test
    public void 被跳过Sheet的读取问题不进报告() throws IOException {
        // 未声明的 Sheet 属于「这次不导的表」，它的公式/合并问题与本次无关。
        SheetGrid data = grid("道具", new String[]{"编号"}, new String[]{"1"});
        SheetGrid doc = new SheetGrid("test.xlsx", "道具使用说明",
                TestDescriptors.table("道具使用说明", new String[]{"说明"}, new String[]{"随便写"}).rows(),
                List.of(new ConfigProblem("test.xlsx", "道具使用说明", 3, "", null, "公式单元格")),
                List.of(new MergedRegion(3, 3, 1, 2)));
        TableDescriptor table = new TableDescriptor("item.prop", "test.xlsx", List.of(
                TestDescriptors.sheet("道具", "prop", TestDescriptors.key("id", "编号", "int"))));

        ConfigChecker.Result result = ConfigChecker.check(table, DUMMY, source(data, doc));

        assertEquals(result.problems().toString(), 0, result.problems().size());
        assertEquals(List.of("道具使用说明"), result.skippedSheets());
    }

    @Test
    public void 警告不算失败但会列出来() throws IOException {
        SheetGrid grid = new SheetGrid("test.xlsx", "道具",
                TestDescriptors.table("道具", new String[]{"编号"}, new String[]{"1"}).rows(),
                List.of(ConfigProblem.warning("test.xlsx", "道具", 3, "", null, "公式单元格")),
                List.of());
        TableDescriptor table = new TableDescriptor("item.prop", "test.xlsx", List.of(
                TestDescriptors.sheet("道具", "prop", TestDescriptors.key("id", "编号", "int"))));

        ConfigChecker.Result result = ConfigChecker.check(table, DUMMY, source(grid));

        assertTrue("警告不该让校验失败", result.ok());
        assertEquals(0, result.errors().size());
        assertEquals(1, result.warnings().size());
        assertEquals(1, result.problems().size());
    }

    @Test
    public void 读取阶段的问题也被汇总() throws IOException {
        SheetGrid grid = new SheetGrid("test.xlsx", "道具",
                TestDescriptors.table("道具", new String[]{"编号"}, new String[]{"1"}).rows(),
                List.of(new ConfigProblem("test.xlsx", "道具", 3, "", null, "公式单元格")),
                List.of());
        TableDescriptor table = new TableDescriptor("item.prop", "test.xlsx", List.of(
                TestDescriptors.sheet("道具", "prop", TestDescriptors.key("id", "编号", "int"))));

        ConfigChecker.Result result = ConfigChecker.check(table, DUMMY, source(grid));

        assertEquals(1, result.problems().size());
        assertTrue(result.problems().get(0).message().contains("公式单元格"));
    }
}
