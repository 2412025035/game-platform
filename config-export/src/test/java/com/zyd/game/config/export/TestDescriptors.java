package com.zyd.game.config.export;

import com.zyd.game.config.schema.FieldSpec;
import com.zyd.game.config.schema.SheetDescriptor;
import com.zyd.game.config.schema.SheetSchema;
import com.zyd.game.config.schema.TableDescriptor;
import com.zyd.game.config.schema.TypeText;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertTrue;

/**
 * 用例用的构造器：网格 + 声明 + 绑定，避免每个用例手拼一堆对象。
 *
 * <p>网格默认按真实文件的形状造：<b>第 1 行中文列名、第 2 行说明（工具不读）、第 3 行起数据</b>。
 * 这样用例本身就在验证「说明行会被忽略」。
 */
final class TestDescriptors {

    private TestDescriptors() {
    }

    /** 普通字段。 */
    static FieldSpec field(String name, String column, String type) {
        return TypeText.parse(type, name, column, false);
    }

    /** 主键字段。 */
    static FieldSpec key(String name, String column, String type) {
        return TypeText.parse(type, name, column, true);
    }

    /** 带默认值的字段（有默认值 = 可以空）。 */
    static FieldSpec fieldWithDefault(String name, String column, String type, String defaultValue) {
        FieldSpec base = TypeText.parse(type, name, column, false);
        return new FieldSpec(base.name(), base.column(), base.kind(), base.key(), false,
                base.min(), base.max(), base.maxLength(), base.enumValues(),
                base.refTarget(), base.refRequireAll(), defaultValue);
    }

    /** 声明一个 Sheet（产物名默认与 Sheet 名相同；中文列名在第 1 行，数据从第 3 行开始）。 */
    static SheetDescriptor sheet(String name, FieldSpec... fields) {
        return sheet(name, name, fields);
    }

    /** 声明一个 Sheet，指定产物名。 */
    static SheetDescriptor sheet(String name, String table, FieldSpec... fields) {
        return new SheetDescriptor(name, table, 1, 3, Arrays.asList(fields));
    }

    /** 声明一个 Sheet，指定数据起始行。 */
    static SheetDescriptor sheet(String name, int dataStartRow, FieldSpec... fields) {
        return new SheetDescriptor(name, name, 1, dataStartRow, Arrays.asList(fields));
    }

    /** 造网格：r1 中文列名 / r2 说明（空）/ r3 起数据。 */
    static SheetGrid table(String sheetName, String[] labels, String[]... data) {
        List<List<String>> rows = new ArrayList<>();
        rows.add(Arrays.asList(labels));
        rows.add(Collections.emptyList());
        for (String[] row : data) {
            rows.add(Arrays.asList(row));
        }
        return SheetGrid.of("test.xlsx", sheetName, rows);
    }

    /** 造任意形状的网格（用例自己给每一行）。 */
    static SheetGrid raw(String sheetName, String[]... rows) {
        List<List<String>> list = new ArrayList<>();
        for (String[] row : rows) {
            list.add(Arrays.asList(row));
        }
        return SheetGrid.of("test.xlsx", sheetName, list);
    }

    /**
     * 绑定并断言成功。
     *
     * @param table 产物名（覆盖声明里的值，让用例不必在每个 sheet(...) 里重复写）
     */
    static SheetSchema bind(SheetGrid grid, SheetDescriptor sheet, String table) {
        SheetDescriptor withTable = new SheetDescriptor(sheet.sheetPattern(), table,
                sheet.labelRow(), sheet.dataStartRow(), sheet.fields());
        SchemaBinder.Result result = SchemaBinder.bind(withTable, grid);
        assertTrue(result.problems().toString(), result.ok());
        return result.schema();
    }
}
