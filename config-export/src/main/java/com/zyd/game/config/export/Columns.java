package com.zyd.game.config.export;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * <b>按中文列名定位列</b>：把「第 1 行的中文名」映射成列号。
 *
 * <p><b>为什么要有这一层</b>：字段声明用的是中文列名（{@code column="物品上限"}），
 * 而读单元格需要列号。每次校验前扫一遍表头建一次映射，比让每个字段各自保存列号安全 ——
 * 列号会随「在前面插一列」整体错位，而错位后输出看起来完全正常。
 *
 * <p><b>重复列名取第一个</b>：真正的重复由 {@link SchemaBinder} 报错；
 * 这里只需要一个确定的行为，不能因为重复就返回 {@code null} 让上层误以为「这列不存在」。
 *
 * <p><b>并发</b>：无状态，返回的 Map 不可变。
 */
final class Columns {

    private Columns() {
    }

    /** 扫描表头行，得到 中文列名 → 列号（1 起）。空白列名忽略。 */
    static Map<String, Integer> indexByLabel(SheetGrid grid, int labelRow) {
        Map<String, Integer> index = new LinkedHashMap<>();
        int count = grid.columnCount();
        for (int column = 1; column <= count; column++) {
            String label = grid.cell(labelRow, column);
            if (label == null || label.isBlank()) {
                continue;
            }
            index.putIfAbsent(label.trim(), column);
        }
        return java.util.Collections.unmodifiableMap(index);
    }

    /** 按列名取单元格；列名不存在时返回 {@code null}。 */
    static String cell(SheetGrid grid, int row, Map<String, Integer> index, String column) {
        Integer columnIndex = index.get(column);
        return columnIndex == null ? null : grid.cell(row, columnIndex);
    }
}
