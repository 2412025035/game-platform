package com.zyd.game.config.export;

import java.util.regex.Pattern;

/**
 * <b>一条运营参数的 base 值</b>：{@code (TableName, ParamKey) → ParamValue}。
 *
 * <p><b>定位</b>：写侧内部值对象，只在「生成 {@code config_param} 的 SQL」这条路上用。
 * 它不是产物行 —— 运营参数不进 {@code .jsonl} 产物，进的是库里的 {@code config_param}
 * （两张表的口径见 {@code platform/docs/config-strategy.md} §9 与 {@code db/schema/11-platform_config.schema.sql}）。
 *
 * <p><b>为什么值一律是字符串</b>：存储层不猜类型。同一列在策划眼里是「100」还是「100 秒」
 * 取决于读取方怎么解释，写库时替它决定类型，之后改语义就得改表。
 *
 * <p><b>为什么 {@code table} / {@code key} 要校验形态</b>：这两个字段会被拼进 SQL 的
 * <b>字符串字面量</b>。值走转义，键走白名单 —— 键里出现引号或分号只可能是配置文件写错了
 * 或有人想注入，两种都该在生成 SQL 之前就失败，而不是让它进到一个会被人工 review 的脚本里。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param table 配置表逻辑名（与描述符里的 {@code Sheet/@table} 一致），例如 {@code activity}
 * @param key   参数键，表内唯一，例如 {@code openCost}
 * @param value 参数值（字符串原样入库）
 */
public record ParamRow(String table, String key, String value) {

    /** 表名允许的形态：字母数字下划线点，1~64。与 {@code config_param.TableName} 的长度一致。 */
    private static final Pattern TABLE = Pattern.compile("[A-Za-z0-9_.]{1,64}");

    /** 键允许的形态：字母数字下划线点冒号连字符，1~128。与 {@code config_param.ParamKey} 一致。 */
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.:\\-]{1,128}");

    public ParamRow {
        if (table == null || !TABLE.matcher(table).matches()) {
            throw new IllegalArgumentException("配置表名不合法（只允许字母数字与 _ . ：，1~64）：「" + table + "」");
        }
        if (key == null || !KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("参数键不合法（只允许字母数字与 _ . : -，1~128）：「" + key + "」");
        }
        if (value == null) {
            throw new IllegalArgumentException("参数值不能是 null（空串是合法的值）：" + table + "." + key);
        }
    }

    /** 供日志与报告用的标识：{@code table.key}。 */
    public String id() {
        return table + "." + key;
    }
}
