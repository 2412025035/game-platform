package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;
import com.zyd.game.config.schema.SheetDescriptor;
import com.zyd.game.config.schema.SheetSchema;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link SchemaBinder} 的用例：声明与真实表对不上时的三条守卫。
 *
 * <p>这三条正是旧导表工具「改一个列名就静默变空」的洞 ——
 * 它只在产物里少一个属性，没有任何地方会说「你改的这一列没人读」。
 */
public class SchemaBinderTest {

    private static SchemaBinder.Result bind(SheetGrid grid, SheetDescriptor sheet) {
        return SchemaBinder.bind(sheet, grid);
    }

    @Test
    public void 正常绑定且说明行被忽略() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "名字", "物品上限"},
                new String[]{"1201015", "返灵丹", "0"});
        SheetDescriptor sheet = TestDescriptors.sheet("道具", "prop",
                TestDescriptors.key("id", "编号", "int:>0"),
                TestDescriptors.field("name", "名字", "string:..20"),
                TestDescriptors.fieldWithDefault("limit", "物品上限", "int:>=0", "0"));

        SchemaBinder.Result result = bind(grid, sheet);

        assertTrue(result.problems().toString(), result.ok());
        SheetSchema schema = result.schema();
        assertEquals("prop", schema.tableName());
        assertEquals(1, schema.labelRow());
        assertEquals(3, schema.dataStartRow());
        assertEquals(List.of("id", "name", "limit"), schema.fieldNames());
    }

    @Test
    public void 声明了但表里没有这一列时报错() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "名字"},
                new String[]{"1", "关羽"});
        SheetDescriptor sheet = TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("name", "名字", "string"),
                TestDescriptors.field("limit", "物品上限", "int"));

        SchemaBinder.Result result = bind(grid, sheet);

        assertFalse(result.ok());
        assertEquals(1, result.problems().size());
        ConfigProblem problem = result.problems().get(0);
        assertEquals("物品上限", problem.column());
        assertEquals(1, problem.row());
        assertTrue(problem.message(), problem.message().contains("没有这一列"));
    }

    @Test
    public void 表里有数据但没声明时报错() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "名字", "偷偷加的列"},
                new String[]{"1", "关羽", "值"});
        SheetDescriptor sheet = TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("name", "名字", "string"));

        SchemaBinder.Result result = bind(grid, sheet);

        assertFalse(result.ok());
        assertEquals(result.problems().toString(), 1, result.problems().size());
        assertTrue(result.problems().get(0).message(),
                result.problems().get(0).message().contains("偷偷加的列"));
        assertTrue(result.problems().get(0).message(),
                result.problems().get(0).message().contains("白填"));
    }

    @Test
    public void 未声明的空列不报错() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "", "名字"},
                new String[]{"1", "", "关羽"});
        SheetDescriptor sheet = TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("name", "名字", "string"));

        SchemaBinder.Result result = bind(grid, sheet);

        assertTrue(result.problems().toString(), result.ok());
    }

    @Test
    public void 表头重名时报错并指出两列() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "编号"},
                new String[]{"1", "2"});
        SheetDescriptor sheet = TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int"));

        SchemaBinder.Result result = bind(grid, sheet);

        assertFalse(result.ok());
        assertTrue(result.problems().toString(), result.problems().toString().contains("中文名都是「编号」"));
    }

    @Test
    public void 没有主键时报错() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号"},
                new String[]{"1"});
        SheetDescriptor sheet = TestDescriptors.sheet("道具",
                TestDescriptors.field("id", "编号", "int"));

        SchemaBinder.Result result = bind(grid, sheet);

        assertFalse(result.ok());
        assertTrue(result.problems().toString(), result.problems().toString().contains("没有主键"));
    }

    @Test
    public void 没有中文名的列有数据时报错() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", ""},
                new String[]{"1", "悄悄填了值"});
        SheetDescriptor sheet = TestDescriptors.sheet("道具",
                TestDescriptors.key("id", "编号", "int"));

        SchemaBinder.Result result = bind(grid, sheet);

        assertFalse(result.ok());
        assertTrue(result.problems().toString(), result.problems().toString().contains("无中文名"));
    }
}
