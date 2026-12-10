package com.zyd.game.gm.tablerefresh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * {@link TableFileParser} 的契约：文件名即表名、顶层必须是数组、每行列必须一致。
 *
 * <p>这三条各自对应一次会静默出错的事故：
 * <ul>
 * <li>文件名与表名对不上 → 刷错表（而「刷成功」的日志看不出问题）；</li>
 * <li>顶层不是数组 → 解析出一个「看起来是对象」的东西，字段对不上；</li>
 * <li>行间列不一致 → 缺的列静默变成 NULL/默认值（线上表现为「某个参数莫名回默认」）。</li>
 * </ul>
 */
class TableFileParserTest {

    @Test
    void tableNameIsTheFileStem() {
        assertEquals("activity_a_param", TableFileParser.tableNameOf("activity_a_param.json"));
        assertEquals("activity_a_param", TableFileParser.tableNameOf("/tmp/dir/activity_a_param.json"));
        assertEquals("activity_a_param", TableFileParser.tableNameOf("C:\\\\tmp\\\\activity_a_param.json"));
        assertEquals("activity_a_param", TableFileParser.tableNameOf("activity_a_param"));
    }

    @Test
    void blankFileNameIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> TableFileParser.tableNameOf("  "));
        assertThrows(IllegalArgumentException.class, () -> TableFileParser.tableNameOf(".json"));
    }

    @Test
    void nonIdentifierTableNameIsRejected() {
        // 表名会被拼进 DELETE FROM <表>/INSERT INTO <表>，所以必须是普通标识符 ——
        // 光有白名单挡不住「白名单里写了一个带反引号的字符串」。
        assertThrows(IllegalArgumentException.class, () -> TableFileParser.tableNameOf("act`;drop.json"));
        assertThrows(IllegalArgumentException.class, () -> TableFileParser.tableNameOf("1活动.json"));
        assertThrows(IllegalArgumentException.class, () -> TableFileParser.tableNameOf("活动表.json"));
    }

    @Test
    void parsesRowsAndKeepsColumnOrder() {
        TableFileParser.ParsedTable parsed = TableFileParser.parse("t", "t.json", """
                [
                  {"id": 1, "name": "a", "rate": 0.5},
                  {"id": 2, "name": "b", "rate": 1.25}
                ]
                """);

        assertEquals("t", parsed.table());
        assertEquals(List.of("id", "name", "rate"), parsed.columns());
        assertEquals(2, parsed.rowCount());
        assertEquals(new BigDecimal("1"), parsed.rows().get(0).get("id"),
                "数字保留为 BigDecimal（id/金额走 double 会丢精度）");
        assertEquals("a", parsed.rows().get(0).get("name"));
    }

    @Test
    void booleanBecomesOneOrZeroAndNullStaysNull() {
        TableFileParser.ParsedTable parsed = TableFileParser.parse("t", "t.json",
                "[{\"on\": true, \"off\": false, \"note\": null}]");

        assertEquals(1, parsed.rows().get(0).get("on"));
        assertEquals(0, parsed.rows().get(0).get("off"));
        assertNull(parsed.rows().get(0).get("note"), "JSON null 保留为 null（显式 NULL，不是「走默认值」）");
    }

    @Test
    void topLevelMustBeAnArray() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TableFileParser.parse("t", "t.json", "{\"id\": 1}"));
        assertTrue(e.getMessage().contains("顶层必须是数组"), e.getMessage());
    }

    @Test
    void rowMustBeAnObject() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TableFileParser.parse("t", "t.json", "[1, 2]"));
        assertTrue(e.getMessage().contains("第 1 行不是对象"), e.getMessage());
    }

    @Test
    void inconsistentColumnsAreRejectedWithTheLineNumber() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TableFileParser.parse("t", "t.json",
                        "[{\"id\": 1, \"name\": \"a\"}, {\"id\": 2}]"));
        assertTrue(e.getMessage().contains("第 2 行"), "要指到出错的那一行：" + e.getMessage());
        assertTrue(e.getMessage().contains("缺列"), e.getMessage());
        assertTrue(e.getMessage().contains("name"), e.getMessage());
    }

    @Test
    void emptyFileIsRejectedButEmptyArrayMeansClearTheTable() {
        assertThrows(IllegalArgumentException.class, () -> TableFileParser.parse("t", "t.json", "  "));

        // [] 是「这张表现在应该没有行」的合法表达：服务端只执行 DELETE。
        TableFileParser.ParsedTable empty = TableFileParser.parse("t", "t.json", "[]");
        assertEquals(0, empty.rowCount());
        assertTrue(empty.columns().isEmpty());
    }

    @Test
    void nestedStructuresAreRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TableFileParser.parse("t", "t.json", "[{\"id\": 1, \"extra\": {\"a\": 1}}]"));
        assertTrue(e.getMessage().contains("只支持字符串/数字/布尔/null"), e.getMessage());
    }
}
