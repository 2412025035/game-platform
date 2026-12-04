package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;
import com.zyd.game.config.schema.FieldSpec;
import com.zyd.game.config.schema.SheetSchema;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * <b>跨表校验</b>：对应 docs/config-strategy.md §8.1 的第 5~6 条
 * （悬空外键 / 父表每个主键都必须在子表出现）。
 *
 * <h2>为什么必须跨表</h2>
 * 「这个物品 id 是否存在」在单表里无解 —— 它取决于另一张表。而漏掉这条检查的后果是
 * <b>运行期才炸</b>：某个掉落配了一个不存在的物品 id，只有真的掉出来那一刻才会 NPE。
 *
 * <h2>为什么要求目标表是单列主键</h2>
 * 外键值是一个单元格里的<b>一个</b>字符串。目标表如果是复合主键（例如 {@code (hero, level)}），
 * 一个单元格表达不了「指向哪一行」。这种引用应当拆成两列，或者改用子表 ——
 * 所以这里直接报错，而不是猜「是不是想引用第一列」。
 *
 * <h2>确定性</h2>
 * 表名与目标主键都排序后遍历：同一份输入两次校验必须给出同样的顺序与同样的文案，
 * 否则「这次多出来的那条」永远看不出是哪一条。
 *
 * <p><b>并发</b>：无状态，静态方法可并发调用。
 */
public final class CrossSheetValidator {

    private CrossSheetValidator() {
    }

    /**
     * 校验所有表之间的引用。
     *
     * @param schemasByTable 表名 → schema（表名是 {@code ref(...)} 里写的那个名字）
     * @param gridsByTable   表名 → 原始网格（要能取到目标表的数据）
     * @return 全部问题（已排序）
     */
    public static List<ConfigProblem> validate(Map<String, SheetSchema> schemasByTable,
                                               Map<String, SheetGrid> gridsByTable) {
        List<ConfigProblem> problems = new ArrayList<>();
        Set<String> tableNames = new TreeSet<>(schemasByTable.keySet());

        for (String tableName : tableNames) {
            SheetSchema schema = schemasByTable.get(tableName);
            SheetGrid grid = gridsByTable.get(tableName);
            if (grid == null) {
                problems.add(ConfigProblem.sheetLevel(null, schema.sheetName(),
                        "表「" + tableName + "」有 schema 但没有数据网格，无法校验它的外键"));
                continue;
            }
            for (FieldSpec field : schema.fields()) {
                if (!field.isRef()) {
                    continue;
                }
                checkReference(schema, grid, field, schemasByTable, gridsByTable, problems);
            }
        }
        return ConfigProblem.sorted(problems);
    }

    private static void checkReference(SheetSchema schema,
                                       SheetGrid grid,
                                       FieldSpec field,
                                       Map<String, SheetSchema> schemasByTable,
                                       Map<String, SheetGrid> gridsByTable,
                                       List<ConfigProblem> problems) {
        String targetName = field.refTarget();
        SheetSchema target = schemasByTable.get(targetName);
        if (target == null) {
            problems.add(ConfigProblem.sheetLevel(grid.workbook(), grid.sheetName(),
                    "列「" + field.displayName() + "」引用的表「" + targetName + "」不在本次校验范围内："
                            + "要么表名写错，要么那个工作簿没被一起校验"));
            return;
        }
        if (!target.hasSingleKey()) {
            problems.add(ConfigProblem.sheetLevel(grid.workbook(), grid.sheetName(),
                    "列「" + field.displayName() + "」引用的表「" + targetName + "」主键不是单列，"
                            + "一个单元格表达不了「指向哪一行」；请改成两列或改用子表"));
            return;
        }
        SheetGrid targetGrid = gridsByTable.get(targetName);
        if (targetGrid == null) {
            problems.add(ConfigProblem.sheetLevel(grid.workbook(), grid.sheetName(),
                    "列「" + field.displayName() + "」引用的表「" + targetName + "」缺少数据网格"));
            return;
        }

        FieldSpec targetKey = target.keyFields().get(0);
        Set<String> targetKeys = new LinkedHashSet<>();
        for (Row row : SheetValidator.scan(target, targetGrid).rows()) {
            String value = row.value(targetKey.name());
            if (value != null && !value.trim().isEmpty()) {
                targetKeys.add(value.trim());
            }
        }

        Set<String> used = new TreeSet<>();
        for (Row row : SheetValidator.scan(schema, grid).rows()) {
            String raw = row.value(field.name());
            if (raw == null || raw.trim().isEmpty()) {
                continue;
            }
            String value = raw.trim();
            used.add(value);
            if (!targetKeys.contains(value)) {
                problems.add(new ConfigProblem(grid.workbook(), grid.sheetName(), row.excelRow(),
                        field.displayName(), value,
                        "引用的「" + targetName + "." + targetKey.displayName() + "」不存在；"
                                + "目标表共 " + targetKeys.size() + " 个主键"));
            }
        }

        if (field.refRequireAll()) {
            for (String key : new TreeSet<>(targetKeys)) {
                if (!used.contains(key)) {
                    problems.add(new ConfigProblem(grid.workbook(), grid.sheetName(), 0,
                            field.displayName(), key,
                            "父表「" + targetName + "」的主键「" + key + "」在本表里没有任何行；"
                                    + "类型末尾的 ! 表示每个父键都必须出现，"
                                    + "要么补数据，要么去掉 !（若「没有子行」是合法的）"));
                }
            }
        }
    }
}
