package com.zyd.game.sql.console;

import java.util.List;

/**
 * <b>把查询结果写成 CSV 文本</b>（RFC 4180 的够用子集）。
 *
 * <h2>为什么带 UTF-8 BOM</h2>
 * 这份 CSV 的主要去处是 Windows 上的 Excel。不带 BOM 时 Excel 会按本地代码页（简体中文机器上
 * 是 GBK）解释 UTF-8 字节，中文列名与值变成乱码 —— 而文件本身是合法 UTF-8，用记事本打开又正常，
 * 于是「导出坏了」会被归因到导出代码。BOM 是 Excel 认 UTF-8 的唯一可靠信号。
 *
 * <h2>换行为什么是 CRLF</h2>
 * 同一条：Excel 与 Windows 记事本对 CRLF 最不挑。行内值里的换行会被引号包起来，
 * 不会被误认成行分隔。
 *
 * <h2>转义</h2>
 * 值里含逗号、双引号、回车、换行，或首尾有空格时，整体加双引号，内部双引号写成两个。
 * {@code null} 写成空字段（与空串不区分 —— 导出是给人看的，保留 NULL 标记会让人在 Excel 里
 * 把字符串 "NULL" 当成值）。
 *
 * <h2>为什么是「一行一行拼」而不是「一次拼整张表」</h2>
 * 导出走流式：{@link #header(List)} 与 {@link #line(List)} 每次只产出一行，
 * 调用方读一行写一行，内存里不出现整张结果集。这样导出一张百万行的表也不会把堆吃满。
 *
 * <p><b>并发</b>：纯静态方法，无状态。
 */
public final class CsvWriter {

    private CsvWriter() {
    }

    /** 表头行：带 UTF-8 BOM（Excel 认 UTF-8 的唯一可靠信号），行尾 CRLF。 */
    public static String header(List<String> columns) {
        return "\uFEFF" + line(columns);
    }

    /**
     * 一行 CSV（字段按需加引号，行尾 CRLF）。
     *
     * @param cells 单元格；每个元素可以是 {@code null}
     */
    public static String line(List<String> cells) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < cells.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(cell(cells.get(i)));
        }
        return out.append("\r\n").toString();
    }

    /** 单个字段的转义。包内可见：用例直接断言它。 */
    static String cell(String value) {
        if (value == null) {
            return "";
        }
        boolean needsQuotes = value.indexOf(',') >= 0
                || value.indexOf('"') >= 0
                || value.indexOf('\n') >= 0
                || value.indexOf('\r') >= 0
                || value.startsWith(" ")
                || value.endsWith(" ");
        if (!needsQuotes) {
            return value;
        }
        return '"' + value.replace("\"", "\"\"") + '"';
    }
}
