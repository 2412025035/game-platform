package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;
import com.zyd.game.config.schema.FieldSpec;
import com.zyd.game.config.schema.SheetSchema;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * <b>单表校验</b>：docs/config-strategy.md §8.1 的第 1~4 条
 * （类型 / 范围 / 枚举 / 必填 / 主键唯一），外加「中间空行」与「首尾空白」。
 *
 * <p><b>为什么一次报全</b>：一张 1460 行的表如果一次只报一条，策划要来回十几轮。
 * 这里的实现是「把每个格子的每个问题都收进列表」，不做「发现第一条就返回」。
 *
 * <p><b>为什么先 trim 再校验，但把 trim 过的事也报出来</b>：策划从别处复制粘贴时
 * 常常带进空格。直接拒绝会让人困惑（看起来一样），静默接受又会让产物里出现看不见的差异。
 * 所以：校验用 trim 后的值，同时单独报一条「首尾有空白」。
 *
 * <p><b>列按中文名定位</b>（见 {@link Columns}）：字段声明里没有列号，
 * 所以「在前面插一列」不会让整表错位。
 *
 * <p><b>不在这里做的检查</b>：外键是否存在（见 {@link CrossSheetValidator}）、
 * 语义检查（如「某类型不该有某字段」）—— 后者放在加载期，见 §8.2。
 *
 * <p><b>并发</b>：无状态，静态方法可并发调用。
 */
public final class SheetValidator {

    private static final Pattern INTEGRAL = Pattern.compile("-?\\d+");
    private static final Pattern ISO_DATE = Pattern.compile("\\d{4}-\\d{2}-\\d{2}");

    private SheetValidator() {
    }

    /**
     * 校验一个 Sheet。
     *
     * @param schema 已绑定的 schema（{@link SchemaBinder} 成功时才调到这里）
     * @param grid   原始网格
     * @return 全部问题（已按行号排序）
     */
    public static List<ConfigProblem> validate(SheetSchema schema, SheetGrid grid) {
        List<ConfigProblem> problems = new ArrayList<>();
        Map<String, Integer> index = Columns.indexByLabel(grid, schema.labelRow());

        Scan scan = scan(schema, grid);
        if (scan.rows().isEmpty() && scan.blankRows().isEmpty()) {
            problems.add(ConfigProblem.sheetLevel(grid.workbook(), grid.sheetName(),
                    "没有任何数据行（第 " + schema.dataStartRow() + " 行起）。"
                            + "空表通常是配错了路径或忘了填，确认后请补数据或删掉这个 Sheet"));
        }
        for (int blankRow : scan.blankRows()) {
            // 空行不影响产物（数据仍按行号读），只是「第几行」在两次阅读时对不上 —— 警告。
            problems.add(ConfigProblem.warning(grid.workbook(), grid.sheetName(), blankRow, "", null,
                    "数据中间有空行：后面的数据仍会被读到，但空行通常是删行留下的残留，"
                            + "会让「第几行」在两次阅读时对不上"));
        }

        Map<String, Integer> firstRowOfKey = new LinkedHashMap<>();
        for (Row row : scan.rows()) {
            for (FieldSpec field : schema.fields()) {
                checkCell(grid, row, field, index, problems);
            }
            String key = keyOf(schema, row);
            if (!key.isEmpty()) {
                Integer previousRow = firstRowOfKey.putIfAbsent(key, row.excelRow());
                if (previousRow != null) {
                    problems.add(new ConfigProblem(grid.workbook(), grid.sheetName(), row.excelRow(),
                            keyLabel(schema), key,
                            "主键重复：与第 " + previousRow + " 行相同。重复行会让加载期互相覆盖，"
                                    + "且谁生效取决于读取顺序"));
                }
            }
        }
        return ConfigProblem.sorted(problems);
    }

    /**
     * 扫出数据区：非空行 + 中间的空行。
     *
     * <p>「空」的判据是<b>该 Sheet 声明的字段全为空</b>，而不是整行全空 ——
     * 表尾常见的「只有未声明的列有内容」的行不算数据，也不该报空行。
     */
    public static Scan scan(SheetSchema schema, SheetGrid grid) {
        Map<String, Integer> index = Columns.indexByLabel(grid, schema.labelRow());
        int dataStartRow = schema.dataStartRow();
        int lastDataRow = dataStartRow - 1;
        for (int row = grid.lastRowNumber(); row >= dataStartRow; row--) {
            if (!isBlankForSchema(schema, grid, row, index)) {
                lastDataRow = row;
                break;
            }
        }

        List<Row> rows = new ArrayList<>();
        List<Integer> blankRows = new ArrayList<>();
        for (int row = dataStartRow; row <= lastDataRow; row++) {
            if (isBlankForSchema(schema, grid, row, index)) {
                blankRows.add(row);
                continue;
            }
            Map<String, String> values = new LinkedHashMap<>();
            for (FieldSpec field : schema.fields()) {
                values.put(field.name(), Columns.cell(grid, row, index, field.column()));
            }
            rows.add(new Row(row, values));
        }
        return new Scan(rows, blankRows);
    }

    private static boolean isBlankForSchema(SheetSchema schema, SheetGrid grid, int row,
                                            Map<String, Integer> index) {
        for (FieldSpec field : schema.fields()) {
            String value = Columns.cell(grid, row, index, field.column());
            if (value != null && !value.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    private static void checkCell(SheetGrid grid, Row row, FieldSpec field,
                                  Map<String, Integer> index, List<ConfigProblem> problems) {
        String raw = row.value(field.name());
        if (raw == null || raw.isEmpty()) {
            if (field.hasDefault()) {
                return;
            }
            if (field.required()) {
                problems.add(new ConfigProblem(grid.workbook(), grid.sheetName(), row.excelRow(),
                        field.displayName(), null, "必填项为空；期望 " + field.expectation()));
            }
            return;
        }

        String value = raw.trim();
        if (value.isEmpty()) {
            if (field.required()) {
                problems.add(new ConfigProblem(grid.workbook(), grid.sheetName(), row.excelRow(),
                        field.displayName(), raw, "必填项只填了空白字符"));
            }
            return;
        }
        if (!value.equals(raw)) {
            // 产物里写的是 trim 后的值，所以数据本身没错；问题只是「Excel 里看着一样、diff 里不一样」—— 警告。
            problems.add(ConfigProblem.warning(grid.workbook(), grid.sheetName(), row.excelRow(),
                    field.displayName(), raw,
                    "值的首尾有空白字符（校验与产物都按去掉空白后的值处理，但 diff 里看起来像「什么都没变」）"));
        }
        if (!matches(field, value)) {
            problems.add(new ConfigProblem(grid.workbook(), grid.sheetName(), row.excelRow(),
                    field.displayName(), value, "不符合 " + field.expectation()));
        }
    }

    /** 值是否符合字段声明（外键只查非空，存在性由跨表校验负责）。 */
    private static boolean matches(FieldSpec field, String value) {
        switch (field.kind()) {
            case INT: {
                if (!INTEGRAL.matcher(value).matches()) {
                    return false;
                }
                long number;
                try {
                    number = Long.parseLong(value);
                } catch (NumberFormatException e) {
                    return false;
                }
                if (field.min() != null && number < field.min()) {
                    return false;
                }
                return field.max() == null || number <= field.max();
            }
            case DECIMAL: {
                try {
                    new BigDecimal(value);
                    return true;
                } catch (NumberFormatException e) {
                    return false;
                }
            }
            case BOOL:
                return "true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value);
            case STRING:
                return field.maxLength() == null || value.length() <= field.maxLength();
            case ENUM:
                return field.enumValues().contains(value);
            case DATE: {
                if (!ISO_DATE.matcher(value).matches()) {
                    return false;
                }
                try {
                    LocalDate.parse(value);
                    return true;
                } catch (DateTimeParseException e) {
                    return false;
                }
            }
            case REF:
                return true;
            default:
                return false;
        }
    }

    /** 主键串：各主键字段 trim 后用不可见分隔符拼接；任一为空则返回空串（必填检查已报过）。 */
    private static String keyOf(SheetSchema schema, Row row) {
        List<String> parts = new ArrayList<>();
        for (FieldSpec field : schema.keyFields()) {
            String value = row.value(field.name());
            String trimmed = value == null ? "" : value.trim();
            if (trimmed.isEmpty()) {
                return "";
            }
            parts.add(trimmed);
        }
        return String.join("\u0001", parts);
    }

    private static String keyLabel(SheetSchema schema) {
        Set<String> labels = new LinkedHashSet<>();
        for (FieldSpec field : schema.keyFields()) {
            labels.add(field.displayName());
        }
        return String.join("+", labels);
    }

    /**
     * 数据区扫描结果。
     *
     * @param rows      非空数据行（按 Excel 行号升序）
     * @param blankRows 数据中间的空行行号
     */
    public record Scan(List<Row> rows, List<Integer> blankRows) {
    }
}
