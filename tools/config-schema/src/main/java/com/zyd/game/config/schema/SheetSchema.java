package com.zyd.game.config.schema;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * <b>一张表的 schema</b>：产物名 + Sheet 名 + 字段声明（按 Excel 列顺序）。
 *
 * <p><b>为什么表名与 Sheet 名分开</b>：它们不总是相同。产物文件名由表名决定
 * （{@code prop.jsonl}），而 Excel 里的 Sheet 叫「道具」。混成一个之后，
 * 「改名一次」要么动文件、要么动 Sheet，两者都会带来一次无意义的 diff。
 *
 * <p><b>为什么字段保序</b>：JSONL 的键顺序固定为声明顺序（产物规范第 3 条），
 * 所以顺序是契约的一部分，不是实现细节。
 *
 * <p><b>并发</b>：不可变，可跨线程传递。
 *
 * @param tableName    产物名（例如 {@code prop}）
 * @param sheetName    Excel Sheet 名（例如 {@code 道具}）
 * @param fields       字段声明，按描述符里的声明顺序（也就是产物的键顺序）
 * @param labelRow     中文列名所在行（1 起）。校验时要按这一行把「中文列名」解析成列号 ——
 *                     字段用列名定位而不是列号，插列不会让整表错位。
 * @param dataStartRow 数据起始行（1 起）。来自描述符声明而不是常量 —— 每个 Sheet 的表头
 *                     行数可能不同，校验与报错都要按同一套声明解释「第几行」。
 */
public record SheetSchema(String tableName, String sheetName, List<FieldSpec> fields,
                          int labelRow, int dataStartRow) {

    public SheetSchema {
        Objects.requireNonNull(tableName, "tableName");
        Objects.requireNonNull(sheetName, "sheetName");
        fields = List.copyOf(fields);
        if (labelRow < 1) {
            throw new IllegalArgumentException("labelRow 必须 >= 1（实际 " + labelRow + "）");
        }
        if (dataStartRow < 1) {
            throw new IllegalArgumentException("dataStartRow 必须 >= 1（实际 " + dataStartRow + "）");
        }
        if (labelRow >= dataStartRow) {
            throw new IllegalArgumentException("labelRow（" + labelRow + "）必须小于 dataStartRow（"
                    + dataStartRow + "），否则中文列名会被当成数据");
        }
    }

    /** 主键字段（按声明顺序）。复合主键就是多个。 */
    public List<FieldSpec> keyFields() {
        List<FieldSpec> keys = new ArrayList<>();
        for (FieldSpec field : fields) {
            if (field.key()) {
                keys.add(field);
            }
        }
        return keys;
    }

    /** 按字段名查；不存在返回 {@code null}（调用方自己决定报什么错）。 */
    public FieldSpec field(String name) {
        for (FieldSpec field : fields) {
            if (field.name().equals(name)) {
                return field;
            }
        }
        return null;
    }

    /** 字段名列表（按声明顺序），用于生成产物与报错。 */
    public List<String> fieldNames() {
        List<String> names = new ArrayList<>(fields.size());
        for (FieldSpec field : fields) {
            names.add(field.name());
        }
        return names;
    }

    /** 是否是单列主键（外键只能指向单列主键的表，见跨表校验）。 */
    public boolean hasSingleKey() {
        return keyFields().size() == 1;
    }
}
