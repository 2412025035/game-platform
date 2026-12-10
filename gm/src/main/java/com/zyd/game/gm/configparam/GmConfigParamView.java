package com.zyd.game.gm.configparam;

import com.zyd.game.misc.configparam.ConfigParamValue;

/**
 * <b>管理页面看到的一行参数</b>：生效值 + base + 覆盖来源。
 *
 * <p><b>为什么把三者一起返回</b>：只给生效值的话，页面上没法回答「这个值是谁定的」。
 * 规则要求列表永远显示「base 值 → 覆盖值 → 谁 / 为什么 / 已生效多久」，
 * 而那几样缺任何一个，「现在生效的到底是谁写的」就得再去查库。
 *
 * <p><b>{@code baseValue} 可能是 {@code null}</b>：GM 给「导出还不知道」的键设了覆盖。
 * 页面要把它显示成「（导出里没有这个键）」，不能显示成空串 —— 那会被读成「base 是空的」。
 *
 * <h2>为什么是 {@code overrideAgeMs} 而不是「何时到期」（2026-12-10）</h2>
 * 覆盖不再有到期时刻。仅剩的风险是「忘了撤销」，所以页面要能一眼看出
 * <b>这条覆盖活了多久</b>：活了 30 天的覆盖和刚写 5 分钟的覆盖，处置方式完全不同。
 * 只给 {@code overrideAtMs} 需要人自己减（看板不是计算器）。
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
 * @param overrideAtMs   覆盖写入时刻（epoch 毫秒）；没有覆盖时为 {@code null}
 * @param overrideAgeMs  覆盖已生效多久（毫秒，按传入时刻算）；没有覆盖时为 {@code null}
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
        Long overrideAtMs,
        Long overrideAgeMs,
        boolean hotfixAllowed) {

    /**
     * 由读取侧的值对象构造视图（按系统时钟算「已生效多久」）。
     *
     * @param value         读取侧的生效值（带来源）
     * @param hotfixAllowed 该键是否在白名单里
     * @return 视图
     */
    public static GmConfigParamView of(ConfigParamValue value, boolean hotfixAllowed) {
        return of(value, hotfixAllowed, System.currentTimeMillis());
    }

    /**
     * 由读取侧的值对象构造视图（指定「现在」，便于用例断言年龄）。
     *
     * @param value         读取侧的生效值（带来源）
     * @param hotfixAllowed 该键是否在白名单里
     * @param nowMs         计算「已生效多久」用的当前时刻（epoch 毫秒）
     * @return 视图
     */
    public static GmConfigParamView of(ConfigParamValue value, boolean hotfixAllowed, long nowMs) {
        boolean overridden = value.isOverridden();
        Long overrideAt = overridden ? value.override().createdAtMs() : null;
        Long age = overrideAt == null ? null : Math.max(0L, nowMs - overrideAt);
        return new GmConfigParamView(
                value.table(),
                value.key(),
                value.baseValue(),
                value.effectiveValue(),
                overridden,
                overridden ? value.override().value() : null,
                overridden ? value.override().operator() : null,
                overridden ? value.override().reason() : null,
                overrideAt,
                age,
                hotfixAllowed);
    }
}