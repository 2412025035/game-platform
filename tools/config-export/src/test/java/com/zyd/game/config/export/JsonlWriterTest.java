package com.zyd.game.config.export;

import com.zyd.game.config.schema.FieldSpec;
import com.zyd.game.config.schema.SheetSchema;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link JsonlWriter} 的用例：docs/config-strategy.md §12.1.1 的产物规范。
 *
 * <p>这些断言就是「导出成什么」的定义 —— 改任何一条都等于改产物契约，
 * 读取方（`misc` 的加载器、客户端、diff 工具）都会受影响。
 */
public class JsonlWriterTest {

    /** 按给定字段绑定（每个用例只声明自己用到的列，避免「声明了但没有这一列」）。 */
    private static SheetSchema bind(SheetGrid grid, FieldSpec... fields) {
        return TestDescriptors.bind(grid, TestDescriptors.sheet("道具", "prop", fields), "prop");
    }

    @Test
    public void 键顺序按声明顺序而不是列顺序() {
        // 列顺序是「名字, 编号」，声明顺序是「id, name, limit, note」。
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"名字", "编号", "物品上限", "备注"},
                new String[]{"关羽", "1", "99", ""});
        SheetSchema schema = bind(grid,
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("name", "名字", "string"),
                TestDescriptors.fieldWithDefault("limit", "物品上限", "int:>=0", "0"),
                TestDescriptors.field("note", "备注", "string?"));

        List<String> lines = JsonlWriter.render(schema, grid);

        assertEquals("{\"id\":1,\"name\":\"关羽\",\"limit\":99}", lines.get(0));
    }

    @Test
    public void 按主键数值升序而不是字符串序() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "名字"},
                new String[]{"10", "十"},
                new String[]{"9", "九"},
                new String[]{"100", "一百"});
        SheetSchema schema = bind(grid,
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("name", "名字", "string"));

        List<String> lines = JsonlWriter.render(schema, grid);

        assertEquals(3, lines.size());
        assertTrue(lines.get(0), lines.get(0).startsWith("{\"id\":9,"));
        assertTrue(lines.get(1), lines.get(1).startsWith("{\"id\":10,"));
        assertTrue(lines.get(2), lines.get(2).startsWith("{\"id\":100,"));
    }

    @Test
    public void 空值省略且默认值生效() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "名字", "物品上限", "备注"},
                new String[]{"1", "关羽", "", ""});
        SheetSchema schema = bind(grid,
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("name", "名字", "string"),
                TestDescriptors.fieldWithDefault("limit", "物品上限", "int:>=0", "0"),
                TestDescriptors.field("note", "备注", "string?"));

        List<String> lines = JsonlWriter.render(schema, grid);

        // limit 有默认值 0 → 写出来；note 可空且无默认 → 省略（不是 null）
        assertEquals("{\"id\":1,\"name\":\"关羽\",\"limit\":0}", lines.get(0));
        assertTrue(!lines.get(0).contains("null"));
    }

    @Test
    public void 数字归一化() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "名字", "物品上限"},
                new String[]{"007", "关羽", "005"});
        SheetSchema schema = bind(grid,
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("name", "名字", "string"),
                TestDescriptors.field("limit", "物品上限", "int"));

        List<String> lines = JsonlWriter.render(schema, grid);

        assertEquals("{\"id\":7,\"name\":\"关羽\",\"limit\":5}", lines.get(0));
    }

    @Test
    public void 小数用平铺写法且去掉尾零() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "比例"},
                new String[]{"1", "0.500"},
                new String[]{"2", "100"});
        SheetSchema schema = bind(grid,
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("ratio", "比例", "decimal"));

        List<String> lines = JsonlWriter.render(schema, grid);

        assertEquals("{\"id\":1,\"ratio\":0.5}", lines.get(0));
        assertEquals("{\"id\":2,\"ratio\":100}", lines.get(1));
    }

    @Test
    public void 布尔写true和false() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "上架"},
                new String[]{"1", "TRUE"},
                new String[]{"2", "false"});
        SheetSchema schema = bind(grid,
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("using", "上架", "bool"));

        List<String> lines = JsonlWriter.render(schema, grid);

        assertEquals("{\"id\":1,\"using\":true}", lines.get(0));
        assertEquals("{\"id\":2,\"using\":false}", lines.get(1));
    }

    @Test
    public void 字符串转义但中文原样保留() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "名字"},
                new String[]{"1", "他说\"你好\"\n第二行\\反斜杠"});
        SheetSchema schema = bind(grid,
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("name", "名字", "string"));

        List<String> lines = JsonlWriter.render(schema, grid);

        String line = lines.get(0);
        assertTrue(line, line.contains("他说\\\"你好\\\""));
        assertTrue(line, line.contains("\\n第二行"));
        assertTrue(line, line.contains("\\\\反斜杠"));
        assertTrue("中文不能被转义成 \\uXXXX：" + line, line.contains("你好"));
        assertTrue(line, !line.contains("\\u4f60"));
    }

    @Test
    public void 同一份输入两次渲染完全相同() {
        SheetGrid grid = TestDescriptors.table("道具",
                new String[]{"编号", "名字"},
                new String[]{"2", "乙"},
                new String[]{"1", "甲"});
        SheetSchema schema = bind(grid,
                TestDescriptors.key("id", "编号", "int"),
                TestDescriptors.field("name", "名字", "string"));

        List<String> first = JsonlWriter.render(schema, grid);
        List<String> second = JsonlWriter.render(schema, grid);

        assertEquals(first, second);
    }

    @Test
    public void 文件内容是UTF8加LF且末尾恰好一个换行() {
        List<String> lines = List.of("{\"id\":1}", "{\"id\":2}");

        byte[] bytes = JsonlWriter.toBytes(lines);

        String text = new String(bytes, StandardCharsets.UTF_8);
        assertEquals("{\"id\":1}\n{\"id\":2}\n", text);
        assertTrue("不能出现 CRLF", !text.contains("\r"));
    }

    @Test
    public void 空表输出零字节() {
        assertArrayEquals(new byte[0], JsonlWriter.toBytes(List.of()));
    }
}
