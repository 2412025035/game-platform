package com.zyd.game.config.schema;

import com.zyd.game.config.schema.FieldSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * <b>一个 Sheet 的声明</b>：从哪一行开始是数据、中文列名在第几行、有哪些字段。
 *
 * <h2>为什么字段声明在这里，而不是在 Excel 表头</h2>
 * 两条路都能做到「schema 只有一份」，取舍见 docs/config-strategy.md §4.4：
 * 放表头要求策划会写 {@code int:>=0}，而且 Excel 是二进制、评审看不见；
 * 放这里则程序负责类型，XML 可 diff、可评审、可写注释，策划只填数据。
 *
 * <h2>为什么用中文列名（{@link FieldSpec#column()}）而不是列号</h2>
 * 列号会随「在前面插一列」整体错位，而错位后输出看起来完全正常。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param sheetPattern Sheet 名正则（整串匹配，避免「道具」误命中「道具使用说明」）
 * @param table        产物名（{@code prop}）。<b>每个 Sheet 一个</b>：一个工作簿里的
 *                     「道具 / 材料 / 碎片」各自产出 {@code prop.jsonl} / {@code stuff.jsonl} /
 *                     {@code piece.jsonl}，不能都叫工作簿的名字
 * @param labelRow     中文列名所在行（1 起）
 * @param dataStartRow 数据起始行（1 起，必须大于 {@code labelRow}）
 * @param fields       字段声明，顺序即产物的键顺序
 */
public record SheetDescriptor(
        String sheetPattern,
        String table,
        int labelRow,
        int dataStartRow,
        List<FieldSpec> fields) {

    public SheetDescriptor {
        if (sheetPattern == null || sheetPattern.isBlank()) {
            throw new IllegalArgumentException("Sheet 的 name 不能为空");
        }
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("Sheet「" + sheetPattern + "」的 table（产物名）不能为空");
        }
        try {
            Pattern.compile(sheetPattern);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("Sheet 的 name 不是合法正则：「" + sheetPattern + "」", e);
        }
        if (labelRow < 1) {
            throw new IllegalArgumentException("Sheet「" + sheetPattern + "」的 labelRow 必须 >= 1");
        }
        if (dataStartRow <= labelRow) {
            throw new IllegalArgumentException("Sheet「" + sheetPattern + "」的 dataStartRow（"
                    + dataStartRow + "）必须大于 labelRow（" + labelRow + "）");
        }
        if (fields == null || fields.isEmpty()) {
            throw new IllegalArgumentException("Sheet「" + sheetPattern + "」至少要声明一个 Field");
        }
        fields = List.copyOf(new ArrayList<>(fields));
    }

    /** 本声明是否管这个 Sheet（整串匹配）。 */
    public boolean matches(String sheetName) {
        return sheetName != null && Pattern.matches(sheetPattern, sheetName);
    }

    /**
     * 按产物键名（{@link FieldSpec#name()}）找字段声明；没有声明返回 {@code null}。
     *
     * <p>读侧用它判断「产物里这个键有没有被声明」（未声明的键要报错，不能静默接受），
     * 所以「找不到」是正常返回而不是异常。
     *
     * <p><b>为什么线性查而不建 Map</b>：一张表的字段数是几十量级，线性查找在加载期
     * 的耗时不可测量；而多维护一个索引就多一处可能与 {@code fields} 顺序不一致的地方
     * （产物键顺序就是按 {@code fields} 写的，顺序错了 diff 会变）。
     */
    public FieldSpec field(String name) {
        if (name == null) {
            return null;
        }
        for (FieldSpec field : fields) {
            if (field.name().equals(name)) {
                return field;
            }
        }
        return null;
    }
}
