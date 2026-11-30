package com.zyd.game.misc.configparam;

/**
 * <b>一条运营参数的生效值 + 来源</b>：{@code base} 与 {@code override} 合并后的结果。
 *
 * <p><b>为什么把来源一起返回，而不是只返回一个字符串</b>：只给值的话，线上出现异常值时
 * 没人能回答「这是导出写进来的，还是 GM 临时改的、什么时候到期」。GM 页面要显示
 * 「base 值 → 覆盖值 → 谁 / 为什么 / 何时到期」，用的就是这个对象。
 *
 * <p><b>{@code baseValue} 可以是 {@code null}</b>：GM 可以先给一个「导出还不知道」的键设覆盖。
 * 那种情况下 {@link #effectiveValue()} 仍是覆盖值（GM 的动作必须立刻生效），
 * 但 {@link #baseValue()} 为 {@code null}，表示「导出里没有这个键」——
 * 这与「base 是空串」是两件事，不要合并。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param table     配置表逻辑名
 * @param key       参数键
 * @param baseValue base 值；导出里没有这个键时为 {@code null}
 * @param override  生效中的覆盖；没有覆盖时为 {@code null}
 */
public record ConfigParamValue(String table, String key, String baseValue, ConfigParamOverride override) {

    public ConfigParamValue {
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("配置表名不能为空");
        }
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("参数键不能为空：" + table);
        }
        if (baseValue == null && override == null) {
            // 两者都为 null 的行没有意义：它既不是 base 也不是覆盖，读出来只能是个 null。
            throw new IllegalArgumentException("base 与 override 不能同时为空：" + table + "." + key);
        }
        if (override != null && !override.table().equals(table)) {
            throw new IllegalArgumentException("覆盖项的表名与参数不一致：" + table + " vs " + override.table());
        }
        if (override != null && !override.key().equals(key)) {
            throw new IllegalArgumentException("覆盖项的键与参数不一致：" + key + " vs " + override.key());
        }
    }

    /** 生效值：有覆盖用覆盖，否则用 base。 */
    public String effectiveValue() {
        return override != null ? override.value() : baseValue;
    }

    /** 是否被 GM 覆盖（{@code true} 时 {@link #effectiveValue()} 来自 {@link #override()}）。 */
    public boolean isOverridden() {
        return override != null;
    }

    /**
     * 供日志与报告用的标识：{@code table.key}。
     *
     * <p>只用于显示。表名与键名都允许点号，所以字符串拼接<b>不能</b>当唯一键用
     * （{@code a.b + c} 与 {@code a + b.c} 会撞），合并时一律按 {@code (table, key)} 两个字段比较。
     */
    public String id() {
        return table + "." + key;
    }
}
