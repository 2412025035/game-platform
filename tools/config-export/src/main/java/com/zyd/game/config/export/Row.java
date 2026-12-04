package com.zyd.game.config.export;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * <b>一行数据</b>：Excel 行号 + 按字段名索引的值。
 *
 * <p><b>为什么带行号</b>：所有报错都要能指回 Excel 的那一行。生成物的行号与 Sheet 的行号
 * 差着表头 4 行与可能存在的空行，换算关系不稳定 —— 所以行号必须跟着数据走，不能事后推。
 *
 * <p><b>为什么值是 {@code String} 而不是强类型</b>：校验发生在「把字符串变成强类型」之前，
 * 类型转换失败本身就是一条要被报出来的问题（而不是让整个读取中断）。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param excelRow Excel 行号（1 起）
 * @param values   字段名 → 原始值（已 trim 之前的原样值；{@code null} 表示空格子）
 */
public record Row(int excelRow, Map<String, String> values) {

    public Row {
        values = Collections.unmodifiableMap(new LinkedHashMap<>(values));
    }

    /** 取字段值；不存在返回 {@code null}。 */
    public String value(String fieldName) {
        return values.get(fieldName);
    }
}
