package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;
import com.zyd.game.config.schema.FieldSpec;
import com.zyd.game.config.schema.SheetDescriptor;
import com.zyd.game.config.schema.SheetSchema;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <b>把「Sheet 声明 + 实际网格」绑定成 {@link SheetSchema}</b>。
 *
 * <p>它做三件事，都是在<b>声明与表对不上</b>时把问题指出来：
 * <ol>
 *   <li>声明了某一列，但表头里没有这一列（改名了？拼错了？）；</li>
 *   <li>表头里有数据，但声明里没有这一列（填了也白填）；</li>
 *   <li>表头里有重名的中文列（一个列名对应两列，定位必然错）。</li>
 * </ol>
 * 这三条正是旧导表工具「改一个列名就静默变空」的洞：它只在产物里少一个属性，
 * 没有任何地方会说「你改的这一列没人读」。
 *
 * <p><b>为什么绑定与解析分开</b>：解析（{@link DescriptorParser}）只看 XML，不需要 Excel；
 * 绑定需要真实表头。分开之后，XML 的用例不用造 Excel，绑定的用例不用造 XML。
 *
 * <p><b>并发</b>：无状态，静态方法可并发调用。
 */
public final class SchemaBinder {

    private SchemaBinder() {
    }

    /**
     * 绑定一个 Sheet。
     *
     * @param sheet 这个 Sheet 的声明（产物名在 {@link SheetDescriptor#table()} 里）
     * @param grid  实际网格
     * @return 绑定结果；有任一问题则 {@code schema} 为 {@code null}
     */
    public static Result bind(SheetDescriptor sheet, SheetGrid grid) {
        List<ConfigProblem> problems = new ArrayList<>();

        Map<String, Integer> index = Columns.indexByLabel(grid, sheet.labelRow());
        reportDuplicateLabels(grid, sheet.labelRow(), problems);

        Set<String> declaredColumns = new LinkedHashSet<>();
        for (FieldSpec field : sheet.fields()) {
            declaredColumns.add(field.column());
            if (!index.containsKey(field.column())) {
                problems.add(new ConfigProblem(grid.workbook(), grid.sheetName(), sheet.labelRow(),
                        field.column(), null,
                        "描述符声明了列「" + field.column() + "」，但第 " + sheet.labelRow()
                                + " 行没有这一列 —— 是列名改名了，还是描述符写错了？"
                                + "（字段名 " + field.name() + "）"));
            }
        }
        reportUndeclaredData(grid, sheet, index, declaredColumns, problems);

        if (sheet.fields().stream().noneMatch(FieldSpec::key)) {
            problems.add(ConfigProblem.sheetLevel(grid.workbook(), grid.sheetName(),
                    "描述符里没有主键：给主键字段加 key=\"true\"。没有主键就无法判断重复行与引用"));
        }

        SheetSchema schema = problems.isEmpty()
                ? new SheetSchema(sheet.table(), grid.sheetName(), sheet.fields(),
                        sheet.labelRow(), sheet.dataStartRow())
                : null;
        return new Result(schema, problems);
    }

    /** 表头里有重名的中文列：定位会落到第一列上，第二列永远读不到。 */
    private static void reportDuplicateLabels(SheetGrid grid, int labelRow, List<ConfigProblem> problems) {
        Map<String, Integer> firstColumn = new LinkedHashMap<>();
        int count = grid.columnCount();
        for (int column = 1; column <= count; column++) {
            String label = grid.cell(labelRow, column);
            if (label == null || label.isBlank()) {
                continue;
            }
            String key = label.trim();
            Integer previous = firstColumn.putIfAbsent(key, column);
            if (previous != null) {
                problems.add(new ConfigProblem(grid.workbook(), grid.sheetName(), labelRow, key, null,
                        "第 " + column + " 列与第 " + previous + " 列的中文名都是「" + key
                                + "」：按列名定位只能取到前一个，后一列永远读不到"));
            }
        }
    }

    /** 表里有数据但描述符没声明：填了也白填，必须报出来。 */
    private static void reportUndeclaredData(SheetGrid grid, SheetDescriptor sheet,
                                             Map<String, Integer> index,
                                             Set<String> declaredColumns,
                                             List<ConfigProblem> problems) {
        int count = grid.columnCount();
        for (int column = 1; column <= count; column++) {
            String label = grid.cell(sheet.labelRow(), column);
            String trimmed = label == null ? "" : label.trim();
            if (!trimmed.isEmpty() && declaredColumns.contains(trimmed)) {
                continue;
            }
            if (!hasAnyData(grid, column, sheet.dataStartRow())) {
                continue;
            }
            String name = trimmed.isEmpty() ? "第 " + column + " 列（无中文名）" : "列「" + trimmed + "」";
            problems.add(new ConfigProblem(grid.workbook(), grid.sheetName(), 0,
                    trimmed, null,
                    name + " 在数据区有值，但描述符没有声明它 —— 这一列不会被输出，"
                            + "填的数据等于白填"));
        }
    }

    private static boolean hasAnyData(SheetGrid grid, int column, int dataStartRow) {
        for (int row = dataStartRow; row <= grid.lastRowNumber(); row++) {
            String value = grid.cell(row, column);
            if (value != null && !value.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 绑定结果。
     *
     * @param schema   成功时的 schema；有任何问题则为 {@code null}
     * @param problems 全部问题（不因第一条就中断）
     */
    public record Result(SheetSchema schema, List<ConfigProblem> problems) {

        public boolean ok() {
            return schema != null;
        }
    }
}
