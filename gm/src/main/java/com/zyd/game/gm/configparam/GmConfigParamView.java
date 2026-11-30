package com.zyd.game.gm.configparam;

import com.zyd.game.misc.configparam.ConfigParamValue;

/**
 * <b>管理页面看到的一行参数</b>：生效值 + base + 覆盖来源。
 *
 * <p><b>为什么把三者一起返回</b>：只给生效值的话，页面上没法回答「这个值是谁定的」。
 * 规则要求列表永远显示「base 值 → 覆盖值 → 谁 / 为什么 / 何时到期」，
 * 而那三样缺任何一个，「现在生效的到底是谁写的」就得再去查库。
 *
 * <p><b>{@code baseValue} 可能是 {@code null}</b>：GM 给「导出还不知道」的键设了覆盖。
 * 页面要把它显示成「（导出里没有这个键）」，不能显示成空串 —— 那会被读成「base 是空的」。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param table          配置表逻辑名
 * @param key            参数键
 * @param baseValue      base 值（导出写进来的）；导出里没有这个键时为 {@code null}
 * @param effectiveValue 生效值（有覆盖用覆盖，否则用 base）
 * @param overridden     当前是否被覆盖
 * @param overrideValue  覆盖值；没有覆盖时为 {@code null}
 * @param operator       覆盖的操作员；没有覆盖时为 {@code null}
 * @param reason         覆盖原因；没有覆盖时为 {@code null}
 * @param expireAtMs     覆盖到期时刻（epoch 毫秒）；没有覆盖时为 {@code null}
 * @param hotfixAllowed  这个键是否在白名单里（页面据此决定「能不能改」）
 */
public record GmConfigParamView(
        String table,
        String key,
        String baseValue,
        String effectiveValue,
        boolean overridden,
        String overrideValue,
        String operator,
        String reason,
        Long expireAtMs,
        boolean hotfixAllowed) {

    /**
     * 由读取侧的值对象构造视图。
     *
     * @param value         读取侧的生效值（带来源）
     * @param hotfixAllowed 该键是否在白名单里
     * @return 视图
     */
    public static GmConfigParamView of(ConfigParamValue value, boolean hotfixAllowed) {
        boolean overridden = value.isOverridden();
        return new GmConfigParamView(
                value.table(),
                value.key(),
                value.baseValue(),
                value.effectiveValue(),
                overridden,
                overridden ? value.override().value() : null,
                overridden ? value.override().operator() : null,
                overridden ? value.override().reason() : null,
                overridden ? value.override().expireAtMs() : null,
                hotfixAllowed);
    }
}
