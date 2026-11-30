package com.zyd.game.config.schema;

import java.util.ArrayList;
import java.util.List;

/**
 * <b>一个工作簿的声明</b>：工作簿标识 + 源文件 + 每个 Sheet 的声明。
 *
 * <h2>为什么是「工作簿一份」</h2>
 * 工作簿按 owner 拆（docs/config-strategy.md §5.1），所以声明文件跟着工作簿走：
 * 一个策划改自己那份工作簿的字段，不会碰到别人的文件。
 *
 * <h2>为什么 Sheet 用正则而不是精确名</h2>
 * 同一份工作簿里常有「道具 / 道具2 / 道具_旧」这类同构的 Sheet，它们字段一样。
 * 整串匹配保证「道具」不会误命中「道具使用说明」。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param table    工作簿标识（例如 {@code item.prop}）。<b>不是产物名</b> —— 产物名在
 *                 {@link SheetDescriptor#table()}（一个工作簿的多个 Sheet 各自产出不同文件）；
 *                 这里只用于报错定位
 * @param workbook 源文件名（只用于报错定位；实际读哪个文件由调用方决定）
 * @param sheets   每个 Sheet 的声明（按声明顺序，先匹配先用）
 */
public record TableDescriptor(String table, String workbook, List<SheetDescriptor> sheets) {

    public TableDescriptor {
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("Table 的 name 不能为空");
        }
        if (sheets == null || sheets.isEmpty()) {
            throw new IllegalArgumentException("工作簿「" + table + "」至少要声明一个 Sheet");
        }
        sheets = List.copyOf(new ArrayList<>(sheets));
    }

    /**
     * 找出管这个 Sheet 的声明。
     *
     * @return 匹配的声明；没有则 {@code null}。调用方应当把「未声明的 Sheet」列出来并跳过，
     *         而不是猜一个默认值 —— 猜错会把说明行当数据读，而报错会指向看起来正常的行
     */
    public SheetDescriptor forSheet(String sheetName) {
        for (SheetDescriptor sheet : sheets) {
            if (sheet.matches(sheetName)) {
                return sheet;
            }
        }
        return null;
    }
}
