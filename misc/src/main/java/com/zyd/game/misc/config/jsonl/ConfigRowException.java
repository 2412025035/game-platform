package com.zyd.game.misc.config.jsonl;

/**
 * <b>一行数据不满足业务约束</b>：由 {@link JsonlTable#fromJson} 抛出，读取器补上行号后
 * 汇总成 {@link ConfigLoadException}。
 *
 * <h2>为什么单独一个异常，而不是直接抛 IllegalArgumentException</h2>
 * 读取器要知道<b>是哪一列</b>不合格，才能报出「第 137 行 / 列「物品上限」/ 值「-5」」这种
 * 能直接定位到 Excel 单元格的消息。普通异常只有一句话，读者还得自己回去找是哪一列。
 *
 * <p>用它抛出的消息就是「期望」，例如「必须是 1..7 的整数」。不要在这里拼行号 ——
 * 行号由读取器加，因为 {@code fromJson} 看不到自己在第几行。
 *
 * <p><b>并发</b>：异常对象按调用线程创建，不共享。
 */
public final class ConfigRowException extends RuntimeException {

    private final String column;

    private final String value;

    /**
     * @param column  中文列名（与 Excel 表头一致）；不针对某一列时传空串
     * @param value   实际值（{@code null} 表示缺失）；会被截断到 80 字符
     * @param message 期望与原因
     */
    public ConfigRowException(String column, String value, String message) {
        super(message);
        this.column = column == null ? "" : column;
        this.value = value == null || value.length() <= 80 ? value : value.substring(0, 80) + "…";
    }

    /** 中文列名；空串表示不针对某一列。 */
    public String column() {
        return column;
    }

    /** 实际值；{@code null} 表示这个字段缺失。 */
    public String value() {
        return value;
    }
}
