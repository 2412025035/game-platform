package com.zyd.game.misc.configparam;

/**
 * <b>一行运营参数的 base 值</b>：{@code config_param} 里的一行（{@code (TableName, ParamKey) → ParamValue}）。
 *
 * <p><b>定位</b>：读取侧内部值对象。写入由导出流程负责（{@code config-export} 的
 * {@code ParamPublishMain} 生成只写 {@code config_param} 的增量 SQL），读取侧<b>不写</b>这两张表。
 *
 * <p><b>为什么值一律是字符串</b>：存储层不猜类型。同一列在策划眼里是「100」还是「100 秒」，
 * 取决于读取方怎么解释；写库时替它决定类型，之后改语义就得改表。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param table 配置表逻辑名（与描述符里的 {@code Sheet/@table} 一致），例如 {@code activity}
 * @param key   参数键，表内唯一
 * @param value 参数值（字符串原样）
 */
public record ConfigParamBase(String table, String key, String value) {

    public ConfigParamBase {
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("配置表名不能为空");
        }
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("参数键不能为空：" + table);
        }
        if (value == null) {
            throw new IllegalArgumentException("参数值不能是 null（空串是合法的值）：" + table + "." + key);
        }
    }
}
