package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * <b>一个 Sheet 的原始网格</b>：按 Excel 原样读出的字符串矩阵，加上读取阶段发现的问题。
 *
 * <p><b>为什么要有这一层，而不是让校验器直接吃 POI 的 Sheet</b>：校验规则与「怎么取单元格」
 * 是两件事。分开之后用例不需要造 xlsx 就能钉住全部规则，换读取实现（CSV / 数据库）时
 * 校验规则一行不用改。
 *
 * <p><b>空值与空串必须分开</b>：{@code null} 表示单元格<b>没有内容</b>（POI 的 BLANK），
 * 空串表示单元格里是<b>一个空字符串</b>。两者在 Excel 里看起来一样，但语义不同 ——
 * 混成一个就会出现「以为配了空、其实是没配」。实测背景：旧 XML 产物里有 1453 / 1458 行
 * 带着字面量字符串 {@code "null"}，正是因为这条界线在某处丢了。
 *
 * <p><b>为什么合并单元格只记录不报错</b>：它是不是问题取决于位置（数据区 vs 表头上方的标题），
 * 而「数据从第几行开始」只有描述符知道。判断放在 {@link ConfigChecker}。
 *
 * <p><b>并发</b>：构造后只读，所有集合都做了不可变包装。
 *
 * @param workbook      工作簿（文件名，用于报错定位）
 * @param sheetName     Sheet 名
 * @param rows          行（下标 0 = Excel 第 1 行）；每行是列（下标 0 = A 列），元素可为 {@code null}
 * @param problems      读取阶段发现的问题（公式、错误单元格）
 * @param mergedRegions 合并单元格（行列为 1 起）
 */
public record SheetGrid(String workbook, String sheetName, List<List<String>> rows,
                        List<ConfigProblem> problems, List<MergedRegion> mergedRegions) {

    public SheetGrid {
        rows = Collections.unmodifiableList(new ArrayList<>(rows));
        problems = Collections.unmodifiableList(new ArrayList<>(problems));
        mergedRegions = Collections.unmodifiableList(new ArrayList<>(mergedRegions));
    }

    /** 只有网格（用例与 CSV 来源用）。 */
    public static SheetGrid of(String workbook, String sheetName, List<List<String>> rows) {
        return new SheetGrid(workbook, sheetName, rows, List.of(), List.of());
    }

    /**
     * 取单元格。
     *
     * @param excelRow    Excel 行号（1 起）
     * @param columnIndex Excel 列序号（1 起）
     * @return 值；行或列不存在时返回 {@code null}（与「空格子」同义）
     */
    public String cell(int excelRow, int columnIndex) {
        int r = excelRow - 1;
        int c = columnIndex - 1;
        if (r < 0 || r >= rows.size() || c < 0) {
            return null;
        }
        List<String> row = rows.get(r);
        if (c >= row.size()) {
            return null;
        }
        return row.get(c);
    }

    /** 最后一个 Excel 行号（1 起）；空网格返回 0。 */
    public int lastRowNumber() {
        return rows.size();
    }

    /** 最宽一行的列数（Excel 里没有「总列数」，只能扫出来）。 */
    public int columnCount() {
        int max = 0;
        for (List<String> row : rows) {
            if (row.size() > max) {
                max = row.size();
            }
        }
        return max;
    }

    /** 该行是否所有列都为空（{@code null} 或空串）。 */
    public boolean isBlankRow(int excelRow) {
        int r = excelRow - 1;
        if (r < 0 || r >= rows.size()) {
            return true;
        }
        for (String value : rows.get(r)) {
            if (value != null && !value.isEmpty()) {
                return false;
            }
        }
        return true;
    }
}
