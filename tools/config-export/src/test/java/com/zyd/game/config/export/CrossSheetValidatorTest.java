package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;
import com.zyd.game.config.schema.SheetDescriptor;
import com.zyd.game.config.schema.SheetSchema;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link CrossSheetValidator} 的用例：悬空外键、父表完整性、复合主键不可引用。
 *
 * <p>这三条是「单表里查不出来」的：值本身合法（是个整数），但指向了不存在的东西。
 * 漏掉它们的后果是<b>运行期才炸</b> —— 例如某个掉落配了不存在的物品 id，
 * 只有真的掉出来那一刻才会 NPE。
 */
public class CrossSheetValidatorTest {

    private static SheetSchema schema(SheetGrid grid, SheetDescriptor sheet, String table) {
        return TestDescriptors.bind(grid, sheet, table);
    }

    private static Map<String, SheetSchema> schemas(SheetSchema... schemas) {
        Map<String, SheetSchema> map = new LinkedHashMap<>();
        for (SheetSchema schema : schemas) {
            map.put(schema.tableName(), schema);
        }
        return map;
    }

    private static Map<String, SheetGrid> grids(SheetGrid... grids) {
        Map<String, SheetGrid> map = new LinkedHashMap<>();
        for (SheetGrid grid : grids) {
            map.put(grid.sheetName(), grid);
        }
        return map;
    }

    @Test
    public void 合法引用没有报错() {
        SheetGrid hero = TestDescriptors.table("hero",
                new String[]{"编号", "名字"},
                new String[]{"101", "关羽"});
        SheetGrid level = TestDescriptors.table("heroLevel",
                new String[]{"武将", "等级", "生命"},
                new String[]{"101", "1", "1000"});

        List<ConfigProblem> problems = CrossSheetValidator.validate(
                schemas(schema(hero, TestDescriptors.sheet("hero",
                        TestDescriptors.key("id", "编号", "int"),
                        TestDescriptors.field("name", "名字", "string")), "hero"),
                        schema(level, TestDescriptors.sheet("heroLevel",
                                TestDescriptors.key("hero", "武将", "ref(hero)!"),
                                TestDescriptors.key("level", "等级", "int"),
                                TestDescriptors.field("hp", "生命", "int:>=0")), "heroLevel")),
                grids(hero, level));

        assertEquals(problems.toString(), 0, problems.size());
    }

    @Test
    public void 悬空外键与缺失父键分别报出() {
        SheetGrid hero = TestDescriptors.table("hero",
                new String[]{"编号"},
                new String[]{"101"},
                new String[]{"102"});
        SheetGrid level = TestDescriptors.table("heroLevel",
                new String[]{"武将", "等级"},
                new String[]{"101", "1"},
                new String[]{"999", "1"});

        List<ConfigProblem> problems = CrossSheetValidator.validate(
                schemas(schema(hero, TestDescriptors.sheet("hero",
                        TestDescriptors.key("id", "编号", "int")), "hero"),
                        schema(level, TestDescriptors.sheet("heroLevel",
                                TestDescriptors.key("hero", "武将", "ref(hero)!"),
                                TestDescriptors.key("level", "等级", "int")), "heroLevel")),
                grids(hero, level));

        assertEquals(problems.toString(), 2, problems.size());
        String text = problems.toString();
        assertTrue(text, text.contains("引用的「hero.编号」不存在"));
        assertTrue(text, text.contains("主键「102」在本表里没有任何行"));
    }

    @Test
    public void 不带感叹号时不要求每个父键都出现() {
        SheetGrid hero = TestDescriptors.table("hero",
                new String[]{"编号"},
                new String[]{"101"},
                new String[]{"102"});
        SheetGrid skin = TestDescriptors.table("heroSkin",
                new String[]{"武将", "皮肤"},
                new String[]{"101", "1"});

        List<ConfigProblem> problems = CrossSheetValidator.validate(
                schemas(schema(hero, TestDescriptors.sheet("hero",
                        TestDescriptors.key("id", "编号", "int")), "hero"),
                        schema(skin, TestDescriptors.sheet("heroSkin",
                                TestDescriptors.key("hero", "武将", "ref(hero)"),
                                TestDescriptors.key("skin", "皮肤", "int")), "heroSkin")),
                grids(hero, skin));

        assertEquals(problems.toString(), 0, problems.size());
    }

    @Test
    public void 引用不存在的表时指名表名() {
        SheetGrid level = TestDescriptors.table("heroLevel",
                new String[]{"武将", "等级"},
                new String[]{"101", "1"});

        List<ConfigProblem> problems = CrossSheetValidator.validate(
                schemas(schema(level, TestDescriptors.sheet("heroLevel",
                        TestDescriptors.key("hero", "武将", "ref(hero)"),
                        TestDescriptors.key("level", "等级", "int")), "heroLevel")),
                grids(level));

        assertEquals(1, problems.size());
        assertTrue(problems.get(0).message(), problems.get(0).message().contains("不在本次校验范围内"));
    }

    @Test
    public void 复合主键的表不能被单值引用() {
        SheetGrid hero = TestDescriptors.table("hero",
                new String[]{"编号", "阶段"},
                new String[]{"101", "1"});
        SheetGrid skin = TestDescriptors.table("heroSkin",
                new String[]{"武将", "皮肤"},
                new String[]{"101", "1"});

        List<ConfigProblem> problems = CrossSheetValidator.validate(
                schemas(schema(hero, TestDescriptors.sheet("hero",
                        TestDescriptors.key("id", "编号", "int"),
                        TestDescriptors.key("stage", "阶段", "int")), "hero"),
                        schema(skin, TestDescriptors.sheet("heroSkin",
                                TestDescriptors.key("hero", "武将", "ref(hero)"),
                                TestDescriptors.key("skin", "皮肤", "int")), "heroSkin")),
                grids(hero, skin));

        assertEquals(problems.toString(), 1, problems.size());
        assertTrue(problems.get(0).message(), problems.get(0).message().contains("主键不是单列"));
    }

    @Test
    public void 结果顺序稳定且按行号排序() {
        SheetGrid hero = TestDescriptors.table("hero",
                new String[]{"编号"},
                new String[]{"1"});
        SheetGrid level = TestDescriptors.table("heroLevel",
                new String[]{"武将", "等级"},
                new String[]{"999", "1"},
                new String[]{"998", "1"});

        Map<String, SheetSchema> schemas = schemas(
                schema(hero, TestDescriptors.sheet("hero",
                        TestDescriptors.key("id", "编号", "int")), "hero"),
                schema(level, TestDescriptors.sheet("heroLevel",
                        TestDescriptors.key("hero", "武将", "ref(hero)!"),
                        TestDescriptors.key("level", "等级", "int")), "heroLevel"));
        Map<String, SheetGrid> grids = grids(hero, level);

        List<ConfigProblem> first = CrossSheetValidator.validate(schemas, grids);
        List<ConfigProblem> second = CrossSheetValidator.validate(schemas, grids);

        assertEquals(first.size(), second.size());
        for (int i = 0; i < first.size(); i++) {
            assertEquals(first.get(i).format(), second.get(i).format());
        }
        // 「父键缺失」是整表级问题（行号 0）排在最前，之后按行号 3、4 排 ——
        // 与「按值排序」不同，这样报告的顺序与 Excel 里从上往下看一致。
        assertEquals(3, first.size());
        assertEquals(0, first.get(0).row());
        assertEquals(3, first.get(1).row());
        assertEquals(4, first.get(2).row());
    }
}
