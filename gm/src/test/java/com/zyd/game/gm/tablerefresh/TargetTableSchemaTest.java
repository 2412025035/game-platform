package com.zyd.game.gm.tablerefresh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * {@link TargetTableSchema} 的列匹配规则（纯逻辑，不连库）。
 *
 * <p>这三条是「刷库不出静默错」的全部依据：未知列必须报错、必填列必须出现、
 * 大小写按不敏感匹配但写入用真实列名。
 */
class TargetTableSchemaTest {

    private static TargetTableSchema.Column col(String name, boolean nullable,
                                                boolean hasDefault, boolean autoInc) {
        return new TargetTableSchema.Column(name, "varchar", nullable, hasDefault, autoInc);
    }

    private static TargetTableSchema.Table table(TargetTableSchema.Column... columns) {
        return new TargetTableSchema.Table("activity_a_param", List.of(columns));
    }

    @Test
    void mapsFileColumnsToRealTableColumns() {
        TargetTableSchema.Table schema = table(
                col("Id", false, false, true),
                col("ParamValue", true, false, false));

        List<TargetTableSchema.Column> mapped = TargetTableSchema.mapColumns(schema,
                List.of("id", "paramvalue"));

        assertEquals("Id", mapped.get(0).name(), "写入时要用表里的真实列名（日志与 SQL 才对得上）");
        assertEquals("ParamValue", mapped.get(1).name());
    }

    @Test
    void unknownColumnIsRejectedWithTheKnownList() {
        TargetTableSchema.Table schema = table(col("Id", false, false, true), col("Name", true, false, false));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TargetTableSchema.mapColumns(schema, List.of("Id", "Nmae")));

        assertTrue(e.getMessage().contains("Nmae"), e.getMessage());
        assertTrue(e.getMessage().contains("表里现有列"), "要把正确列名给出来：" + e.getMessage());
    }

    @Test
    void missingRequiredColumnIsRejected() {
        // NOT NULL 且无默认值、非自增 —— 文件没给就是插入失败或填了不该有的默认值。
        TargetTableSchema.Table schema = table(
                col("Id", false, false, true),
                col("ParamValue", false, false, false));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TargetTableSchema.mapColumns(schema, List.of("Id")));

        assertTrue(e.getMessage().contains("ParamValue"), e.getMessage());
        assertTrue(e.getMessage().contains("必填列"), e.getMessage());
    }

    @Test
    void nullableOrDefaultedColumnsMayBeOmitted() {
        TargetTableSchema.Table schema = table(
                col("Id", false, false, true),
                col("Note", true, false, false),
                col("UpdatedAtMs", false, true, false));

        List<TargetTableSchema.Column> mapped = TargetTableSchema.mapColumns(schema, List.of("Id"));

        assertEquals(1, mapped.size(), "可空列与有默认值的列可以不出现在文件里");
    }

    @Test
    void duplicateColumnInDifferentCaseIsRejected() {
        TargetTableSchema.Table schema = table(col("Id", false, false, true));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TargetTableSchema.mapColumns(schema, List.of("Id", "id")));

        assertTrue(e.getMessage().contains("重复出现列"), e.getMessage());
    }

    @Test
    void requiredIsOnlyNotNullWithoutDefaultAndNotAutoIncrement() {
        assertTrue(col("A", false, false, false).required());
        assertFalse(col("B", true, false, false).required(), "可空列不是必填");
        assertFalse(col("C", false, true, false).required(), "有默认值不是必填");
        assertFalse(col("D", false, false, true).required(), "自增列不该由文件给");
    }
}
