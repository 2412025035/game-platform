package com.zyd.game.config.params;

import java.util.regex.Pattern;

/**
 * <b>一条运营参数的 base 值</b>：{@code (表, 键) -> 值}。
 *
 * <h2>定位</h2>
 * 写侧与发布侧共用的最小值对象：导表工具（Excel 到 {@code params.jsonl}）、
 * 发布工具的增量 SQL、GM 的「读文件一键发布」都用它。它<b>不是</b>内容表产物 ——
 * 运营参数不进 {@code .jsonl} 内容产物，落库目标是 {@code platform_config.config_param}。
 *
 * <h2>为什么值一律是字符串</h2>
 * 存储层不猜类型。同一个值在策划眼里是「100」还是「100 秒」取决于读取方怎么解释，
 * 写库时替它决定类型，之后要改语义就得改表。
 *
 * <h2>为什么表名与键要校验形态</h2>
 * 这两个字段会进 SQL（绑定参数）与日志/报告。值里的引号是数据，键里的引号只可能是
 * 配置文件写错了或有人想注入 —— 两种都该在解析阶段失败，而不是等到写库。
 * 长度上限与 {@code config_param} 的列宽一致（{@code TableName} 64、{@code ParamKey} 128）：
 * 超出会在 MySQL 里被截断或报错，而那时错误信息里已经看不到原始行。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param table 配置表逻辑名（与 {@code config_param.TableName} 一致），例如 {@code activity}
 * @param key   参数键，表内唯一，例如 {@code openCost}
 * @param value 参数值（字符串原样入库；空串是合法的值）
 */
public record ParamEntry(String table, String key, String value) {

    /** 表名允许的形态：字母数字下划线点，1~64（{@code config_param.TableName} 是 VARCHAR(64)）。 */
    private static final Pattern TABLE = Pattern.compile("[A-Za-z0-9_.]{1,64}");

    /** 键允许的形态：字母数字下划线点冒号连字符，1~128（{@code config_param.ParamKey} 是 VARCHAR(128)）。 */
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.:\\-]{1,128}");

    public ParamEntry {
        if (table == null || !TABLE.matcher(table).matches()) {
            throw new IllegalArgumentException("配置表名不合法（只允许字母数字与 _ . ，1~64）：「" + table + "」");
        }
        if (key == null || !KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("参数键不合法（只允许字母数字与 _ . : -，1~128）：「" + key + "」");
        }
        if (value == null) {
            throw new IllegalArgumentException("参数值不能是 null（空串是合法的值）：" + table + "." + key);
        }
    }

    /**
     * 供日志与报告用的标识：{@code table.key}。
     *
     * <p><b>不要拿它当唯一键</b>：表名与键名都允许点号，{@code a.b + c} 与 {@code a + b.c} 会撞。
     * 需要判重时按 {@code (table, key)} 两个字段比（见 {@link ParamsSnapshot#uniqueSorted(java.util.List)}）。
     */
    public String id() {
        return table + "." + key;
    }
}
