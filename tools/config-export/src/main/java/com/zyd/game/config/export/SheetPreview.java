package com.zyd.game.config.export;

import java.util.ArrayList;
import java.util.List;

/**
 * <b>把网格渲染成对齐的文本表格</b>：给命令行与将来的可视化界面预览用。
 *
 * <p><b>为什么不依赖描述符</b>：预览的用途是「先看看这张表长什么样」，
 * 这时候描述符可能还没写、或者写错了。能看见原始内容，才能判断是描述符错了还是数据错了。
 *
 * <p><b>为什么按显示宽度而不是字符数对齐</b>：中文在等宽字体里占两格。
 * 按 {@code String.length()} 补空格会让含中文的列全部错位，看起来像是数据错列。
 *
 * <p><b>并发</b>：无状态。
 */
public final class SheetPreview {

    /** 单列最大宽度：再长就截断。太宽会让一张 20 列的表横向溢出，反而看不出结构。 */
    private static final int MAX_COLUMN_WIDTH = 24;

    private SheetPreview() {
    }

    /**
     * 渲染前若干行。
     *
     * @param grid    网格
     * @param maxRows 最多显示多少行（含表头行）；小于 1 时按 1 处理
     * @return 可直接打印的文本（每行以 {@code \n} 结尾）
     */
    public static String render(SheetGrid grid, int maxRows) {
        int columns = grid.columnCount();
        StringBuilder out = new StringBuilder();
        out.append("Sheet「").append(grid.sheetName()).append("」 共 ")
                .append(grid.lastRowNumber()).append(" 行 × ").append(columns).append(" 列\n");
        if (columns == 0 || grid.lastRowNumber() == 0) {
            out.append("（空表）\n");
            return out.toString();
        }

        int limit = Math.min(Math.max(maxRows, 1), grid.lastRowNumber());
        List<String[]> shown = new ArrayList<>(limit);
        for (int row = 1; row <= limit; row++) {
            String[] cells = new String[columns];
            for (int column = 1; column <= columns; column++) {
                cells[column - 1] = sanitize(grid.cell(row, column));
            }
            shown.add(cells);
        }

        int[] widths = new int[columns];
        for (String[] cells : shown) {
            for (int c = 0; c < columns; c++) {
                widths[c] = Math.min(MAX_COLUMN_WIDTH, Math.max(widths[c], displayWidth(cells[c])));
            }
        }

        int rowNumberWidth = String.valueOf(limit).length();
        for (int i = 0; i < shown.size(); i++) {
            out.append(padLeft(String.valueOf(i + 1), rowNumberWidth)).append(" │ ");
            for (int c = 0; c < columns; c++) {
                out.append(padRight(clip(shown.get(i)[c], widths[c]), widths[c]));
                if (c < columns - 1) {
                    out.append(" │ ");
                }
            }
            out.append('\n');
            if (i == 0) {
                out.append(" ".repeat(rowNumberWidth)).append(" ├ ");
                for (int c = 0; c < columns; c++) {
                    out.append("─".repeat(widths[c]));
                    if (c < columns - 1) {
                        out.append("─┼─");
                    }
                }
                out.append('\n');
            }
        }
        if (limit < grid.lastRowNumber()) {
            out.append("…（还有 ").append(grid.lastRowNumber() - limit).append(" 行未显示）\n");
        }
        return out.toString();
    }

    /**
     * 把会破坏表格形状的字符换成可见符号。
     *
     * <p>实测：真实工作簿的「填写说明」行里有单元格含换行（一格写三行），
     * 直接打印会把一张表撑成两段，看起来像数据错行。换成 {@code ⏎} 之后
     * 既保住了「这里有换行」这个信息，又不破坏对齐。
     */
    private static String sanitize(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("\r\n", "⏎")
                .replace("\n", "⏎")
                .replace("\r", "⏎")
                .replace("\t", "→");
    }

    /** 显示宽度：CJK 与全角字符按 2 计。 */
    static int displayWidth(String text) {
        if (text == null) {
            return 0;
        }
        int width = 0;
        for (int i = 0; i < text.length(); i++) {
            width += isWide(text.charAt(i)) ? 2 : 1;
        }
        return width;
    }

    private static boolean isWide(char c) {
        return c >= 0x1100 && (c <= 0x115F
                || c == 0x2329 || c == 0x232A
                || (c >= 0x2E80 && c <= 0xA4CF)
                || (c >= 0xAC00 && c <= 0xD7A3)
                || (c >= 0xF900 && c <= 0xFAFF)
                || (c >= 0xFE30 && c <= 0xFE6F)
                || (c >= 0xFF00 && c <= 0xFF60)
                || (c >= 0xFFE0 && c <= 0xFFE6));
    }

    /** 按显示宽度截断，超长时补一个省略号。 */
    private static String clip(String text, int width) {
        if (text == null) {
            return "";
        }
        if (displayWidth(text) <= width) {
            return text;
        }
        StringBuilder out = new StringBuilder();
        int used = 0;
        for (int i = 0; i < text.length(); i++) {
            int charWidth = isWide(text.charAt(i)) ? 2 : 1;
            if (used + charWidth > width - 1) {
                break;
            }
            out.append(text.charAt(i));
            used += charWidth;
        }
        return out.append('…').toString();
    }

    private static String padRight(String text, int width) {
        int padding = width - displayWidth(text);
        return padding <= 0 ? text : text + " ".repeat(padding);
    }

    private static String padLeft(String text, int width) {
        int padding = width - displayWidth(text);
        return padding <= 0 ? text : " ".repeat(padding) + text;
    }
}
