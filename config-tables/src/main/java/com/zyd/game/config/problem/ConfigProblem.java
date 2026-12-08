package com.zyd.game.config.problem;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * <b>一条配置问题</b>：定位到「文件 / 表 / 行 / 列」，并带上实际值与期望。
 *
 * <h2>为什么不用异常</h2>
 * 一次校验要把<b>全部</b>问题报出来。抛异常只能带第一条，于是改一处、再跑一次、
 * 再看到下一条 —— 一张上千行的表能来回十几轮。这里是值对象，聚合交给调用方。
 *
 * <h2>为什么列用中文名而不是列号</h2>
 * 配置的编辑面是 Excel，人看到的是「物品上限」这个表头，不是「第 17 列」。
 * 列号只用于程序定位，不进消息。
 *
 * <h2>两处来源，同一形状</h2>
 * 导出期（Luban 校验 Excel）与装载期（服务端业务规则）都要报「哪一行哪一列错了」。
 * 用同一个类型，日志、页面与用例才能共用一套渲染；各写一份必然漂移。
 *
 * <p><b>并发</b>：不可变，可跨线程传递。
 *
 * @param workbook 文件或表标识（给人看；可为 {@code null}）
 * @param sheet    表名；整表级问题可为空串
 * @param row      行号（<b>1 起</b>）；0 表示不针对某一行。
 *                 导出期是 Excel 行号，装载期是产物里的第 N 条记录
 * @param column   中文列名；空串表示不针对某一列
 * @param value    实际值；{@code null} 表示空（与空串区分）
 * @param message  期望与原因
 * @param severity 严重级别：{@code ERROR} 拦住导入/导出，{@code WARNING} 只报告
 */
public record ConfigProblem(
        String workbook,
        String sheet,
        int row,
        String column,
        String value,
        String message,
        Severity severity) {

    /**
     * 严重级别。
     *
     * <p><b>为什么需要分两级</b>：实测一张 188 行的真实表有 63 个公式单元格。
     * 如果把「公式」当错误，导出永远被拦住 —— 而公式的缓存值通常就是对的，
     * 它只是「可能过期」这个风险。反过来，类型不符、外键不存在这类问题必须拦住，
     * 否则会导出一份看起来正常、实际有错的数据。
     *
     * <p>判据：<b>这条问题会不会让产物「看起来正常但内容是错的」？</b>
     * 会 → {@code ERROR}；只是有风险或有噪音 → {@code WARNING}。
     */
    public enum Severity {
        /** 拦住导入/导出：数据会错，或者根本跑不出来。 */
        ERROR,
        /** 只报告：数据仍然正确，但有风险（公式缓存、首尾空白、中间空行）。 */
        WARNING
    }

    /** 默认按错误构造（绝大多数问题都是错误）。 */
    public ConfigProblem(String workbook, String sheet, int row, String column, String value,
                         String message) {
        this(workbook, sheet, row, column, value, message, Severity.ERROR);
    }

    public boolean isError() {
        return severity == Severity.ERROR;
    }

    /** 警告：不拦导入/导出。 */
    public static ConfigProblem warning(String workbook, String sheet, int row, String column,
                                        String value, String message) {
        return new ConfigProblem(workbook, sheet, row, column, value, message, Severity.WARNING);
    }

    /**
     * 拼成一行人可读的定位串。
     *
     * <p>格式固定为 {@code 文件 / 表 / 第 N 行 / 列「X」 / 值「V」：原因}，
     * 缺的部分整段省略 —— 让「整表级」与「单元格级」两种问题读起来是同一种句子。
     */
    public String format() {
        StringBuilder text = new StringBuilder();
        text.append(workbook == null || workbook.isEmpty() ? "?" : workbook);
        if (sheet != null && !sheet.isEmpty()) {
            text.append(" / ").append(sheet);
        }
        if (row > 0) {
            text.append(" / 第 ").append(row).append(" 行");
        }
        if (column != null && !column.isEmpty()) {
            text.append(" / 列「").append(column).append('」');
        }
        if (value != null) {
            text.append(" / 值「").append(value).append('」');
        }
        text.append("：").append(message);
        return text.toString();
    }

    /** 整表级错误的便捷构造（不指向具体行列）。 */
    public static ConfigProblem sheetLevel(String workbook, String sheet, String message) {
        return new ConfigProblem(workbook, sheet, 0, "", null, message, Severity.ERROR);
    }

    /** 整表级警告的便捷构造（不指向具体行列）。 */
    public static ConfigProblem sheetWarning(String workbook, String sheet, String message) {
        return new ConfigProblem(workbook, sheet, 0, "", null, message, Severity.WARNING);
    }

    /**
     * 按「先文件、再表、再行号」排序。
     *
     * <p>排序是为了让报告稳定可对比：同样的输入两次校验必须给出同样的顺序，
     * 否则「这次多出来的那条」永远看不出是哪一条。
     */
    public static List<ConfigProblem> sorted(List<ConfigProblem> problems) {
        List<ConfigProblem> copy = new ArrayList<>(problems);
        copy.sort(Comparator
                .comparing((ConfigProblem p) -> p.workbook() == null ? "" : p.workbook())
                .thenComparing(p -> p.sheet() == null ? "" : p.sheet())
                .thenComparingInt(ConfigProblem::row)
                .thenComparing(p -> p.column() == null ? "" : p.column())
                .thenComparing(p -> p.message() == null ? "" : p.message()));
        return copy;
    }
}
