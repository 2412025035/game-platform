package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;
import com.zyd.game.config.schema.SheetSchema;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link SheetValidator} 的用例：§8.1 的第 1~4 条 + 中间空行 + 首尾空白 + 默认值。
 *
 * <p>行号断言按「r1 中文列名 / r2 说明 / r3 起数据」这个真实形状 —— 数据从第 3 行开始。
 */
public class SheetValidatorTest {

    @Test
    public void 合法数据没有报错() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "名字", "物品上限"},
                new String[]{"1201015", "返灵丹", "0"},
                new String[]{"1200001", "进阶石", "9999999"});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int:>0"),
                TestDescriptors.field("name", "名字", "string:..20"),
                TestDescriptors.field("limit", "物品上限", "int:>=0")), "prop");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(problems.toString(), 0, problems.size());
    }

    @Test
    public void 整数越界报出列名与期望() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "物品上限"},
                new String[]{"1", "11"});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int:>0"),
                TestDescriptors.field("limit", "物品上限", "int:1..10")), "prop");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(1, problems.size());
        ConfigProblem problem = problems.get(0);
        assertEquals(3, problem.row());
        assertEquals("物品上限", problem.column());
        assertEquals("11", problem.value());
        assertTrue(problem.message(), problem.message().contains("int 1..10"));
    }

    @Test
    public void 非整数报错() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号"},
                new String[]{"abc"});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int")), "prop");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(1, problems.size());
        assertTrue(problems.get(0).message(), problems.get(0).message().contains("不符合 int"));
    }

    @Test
    public void 枚举不在集合内报错() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "溢出策略"},
                new String[]{"1", "emial"});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("overflow", "溢出策略", "enum(clamp,mail,reject,convert)")), "prop");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(1, problems.size());
        assertTrue(problems.get(0).message(),
                problems.get(0).message().contains("enum(clamp,mail,reject,convert)"));
    }

    @Test
    public void 布尔只认true和false() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "上架"},
                new String[]{"1", "1"},
                new String[]{"2", "TRUE"});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("using", "上架", "bool")), "prop");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(problems.toString(), 1, problems.size());
        assertEquals(3, problems.get(0).row());
        assertEquals("1", problems.get(0).value());
    }

    @Test
    public void 必填为空报错而可空为空不报() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "名字", "备注"},
                new String[]{"1", "", ""});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("name", "名字", "string"),
                TestDescriptors.field("note", "备注", "string?")), "prop");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(problems.toString(), 1, problems.size());
        assertEquals("名字", problems.get(0).column());
        assertTrue(problems.get(0).message(), problems.get(0).message().contains("必填项为空"));
    }

    @Test
    public void 有默认值的空单元格不报必填为空() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "物品上限"},
                new String[]{"1", ""});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.fieldWithDefault("limit", "物品上限", "int:>=0", "0")), "prop");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(problems.toString(), 0, problems.size());
    }

    @Test
    public void 主键重复报出前一行() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号"},
                new String[]{"7"},
                new String[]{"7"});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int")), "prop");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(1, problems.size());
        assertEquals(4, problems.get(0).row());
        assertTrue(problems.get(0).message(), problems.get(0).message().contains("与第 3 行相同"));
    }

    @Test
    public void 复合主键按组合判重() {
        SheetGrid grid = TestDescriptors.table("武将等级",
                new String[]{"武将", "等级", "生命"},
                new String[]{"101", "1", "1000"},
                new String[]{"101", "2", "1200"},
                new String[]{"101", "1", "9999"});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("武将等级",
                TestDescriptors.key("hero", "武将", "int"),
                TestDescriptors.key("level", "等级", "int"),
                TestDescriptors.field("hp", "生命", "int")), "heroLevel");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(1, problems.size());
        assertEquals(5, problems.get(0).row());
        assertTrue(problems.get(0).message(), problems.get(0).message().contains("与第 3 行相同"));
    }

    @Test
    public void 中间空行被报出来() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号"},
                new String[]{"1"},
                new String[]{""},
                new String[]{"3"});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int")), "prop");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(1, problems.size());
        assertEquals(4, problems.get(0).row());
        assertTrue(problems.get(0).message(), problems.get(0).message().contains("空行"));
    }

    @Test
    public void 首尾空白单独报一条但仍按去空白后的值校验() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "物品上限"},
                new String[]{"1", " 10 "});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("limit", "物品上限", "int:>=0")), "prop");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(problems.toString(), 1, problems.size());
        assertTrue(problems.get(0).message(), problems.get(0).message().contains("首尾有空白"));
    }

    @Test
    public void 只有表头没有数据行时明确报错() {
        SheetGrid grid = TestDescriptors.table("道具", new String[]{"编号"});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int")), "prop");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(1, problems.size());
        assertTrue(problems.get(0).message(), problems.get(0).message().contains("没有任何数据行"));
    }

    @Test
    public void 日期只认ISO格式与真实日期() {
        SheetGrid grid = TestDescriptors.table("活动",
                new String[]{"编号", "开始"},
                new String[]{"1", "2026-02-30"},
                new String[]{"2", "2026-11-25"});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("活动",
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("from", "开始", "date")), "activity");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(1, problems.size());
        assertEquals(3, problems.get(0).row());
        assertTrue(problems.get(0).message(), problems.get(0).message().contains("date"));
    }

    @Test
    public void 插入一列不会让整表错位() {
        // 在「编号」与「物品上限」之间插一列「备注」：按列名定位，值仍然对得上。
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "备注", "物品上限"},
                new String[]{"1", "随便写", "99"});
        SheetSchema schema = TestDescriptors.bind(grid, TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("note", "备注", "string?"),
                TestDescriptors.field("limit", "物品上限", "int:1..10")), "prop");

        List<ConfigProblem> problems = SheetValidator.validate(schema, grid);

        assertEquals(problems.toString(), 1, problems.size());
        assertEquals("物品上限", problems.get(0).column());
        assertEquals("99", problems.get(0).value());
    }
}
