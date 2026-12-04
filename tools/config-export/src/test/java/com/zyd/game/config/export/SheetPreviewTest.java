package com.zyd.game.config.export;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * {@link SheetPreview} 的用例：中文按两格宽对齐、超长截断、行数截断提示。
 *
 * <p>对齐不是审美问题：按 {@code String.length()} 补空格会让含中文的列全部错位，
 * 看起来像数据错列 —— 而人会先去怀疑数据。
 */
public class SheetPreviewTest {

    private static SheetGrid grid(String sheetName, String[]... rows) {
        List<List<String>> list = new ArrayList<>();
        for (String[] row : rows) {
            list.add(java.util.Arrays.asList(row));
        }
        return SheetGrid.of("test.xlsx", sheetName, list);
    }

    @Test
    public void 含中文的列也能对齐() {
        SheetGrid grid = grid("道具",
                new String[]{"编号", "名字"},
                new String[]{"1", "关羽"},
                new String[]{"2", "张飞飞"});

        String text = SheetPreview.render(grid, 10);

        List<String> contentLines = new ArrayList<>();
        for (String line : text.split("\n")) {
            if (line.contains("│") && !line.contains("├")) {
                contentLines.add(line);
            }
        }
        assertEquals(3, contentLines.size());
        int expected = SheetPreview.displayWidth(contentLines.get(0));
        for (String line : contentLines) {
            assertEquals("每一行的显示宽度必须一致：" + line,
                    expected, SheetPreview.displayWidth(line));
        }
    }

    @Test
    public void 超长内容被截断并补省略号() {
        SheetGrid grid = grid("道具",
                new String[]{"描述"},
                new String[]{"一二三四五六七八九十一二三四五六七八九十一二三四五六七八九十"});

        String text = SheetPreview.render(grid, 10);

        assertTrue(text, text.contains("…"));
    }

    @Test
    public void 行数超限时提示还有多少行() {
        SheetGrid grid = grid("道具",
                new String[]{"编号"},
                new String[]{"1"},
                new String[]{"2"},
                new String[]{"3"});

        String text = SheetPreview.render(grid, 2);

        assertTrue(text, text.contains("还有 2 行未显示"));
    }

    @Test
    public void 单元格里的换行不破坏表格形状() {
        SheetGrid grid = grid("道具",
                new String[]{"编号", "说明"},
                new String[]{"1", "第一行\n第二行"});

        String text = SheetPreview.render(grid, 10);

        for (String line : text.split("\n")) {
            assertTrue("单元格里的换行必须被换掉，否则表格会被撑断：" + line,
                    !line.contains("第二行") || line.contains("⏎"));
        }
        assertTrue(text, text.contains("⏎"));
    }

    @Test
    public void 空表有明确提示() {
        SheetGrid grid = grid("空表");

        String text = SheetPreview.render(grid, 10);

        assertTrue(text, text.contains("空表"));
    }

    @Test
    public void 空格子渲染成空而不是null() {
        SheetGrid grid = grid("道具",
                new String[]{"编号", "备注"},
                new String[]{"1", null});

        String text = SheetPreview.render(grid, 10);

        assertTrue("不能把 null 打印出来：" + text, !text.contains("null"));
    }
}
