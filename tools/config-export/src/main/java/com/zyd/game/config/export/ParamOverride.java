package com.zyd.game.config.export;

import java.util.regex.Pattern;

/**
 * <b>一条运营参数的 GM 覆盖</b>：{@code config_override} 里的一行，写侧<b>只读不写</b>。
 *
 * <p><b>为什么写侧需要读它</b>：导出改了一个键，而这个键当前正被 GM 覆盖 —— 新 base 立刻写进库
 * 也<b>不会生效</b>（生效值 = {@code override ?? base}）。不把这件事说出来，运维必然会问
 * 「我导了库怎么没生效」，然后去查一个不存在的 bug。所以导出的报告里必须有一行
 * 「本次改动的 N 个键里有 M 个被覆盖遮蔽」。
 *
 * <p><b>为什么覆盖数据是「快照文件」而不是直连库</b>：导出工具不持有生产库凭据
 * （{@code docs/reference/config-strategy/export-sql.md} §10：SQL 本身就是评审物）。所以由 GM 导出一份
 * {@code overrides.jsonl} 交给导出侧读；没有这个文件就当作「没有任何覆盖」，
 * 并在报告里写明这一前提 —— 静默假定「没有覆盖」等于把遮蔽报告变成永远为空。
 *
 * <p><b>覆盖不再有到期时刻（2026-12-10）</b>：库里的 {@code ExpireAtMs} 已删除，
 * 覆盖长期生效、只能显式撤销。所以这里也没有「这条覆盖还生效吗」的判据：
 * 文件里出现的每一行都算生效（文件只应该包含 {@code IsActive = 1} 的行）。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param table    配置表逻辑名
 * @param key      参数键
 * @param value    覆盖值
 * @param operator 操作员（GM 账号）
 * @param reason   为什么改（工单号/说明），可为空串
 */
public record ParamOverride(
        String table,
        String key,
        String value,
        String operator,
        String reason) {

    private static final Pattern TABLE = Pattern.compile("[A-Za-z0-9_.]{1,64}");
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_.:\\-]{1,128}");

    public ParamOverride {
        if (table == null || !TABLE.matcher(table).matches()) {
            throw new IllegalArgumentException("覆盖项的配置表名不合法：「" + table + "」");
        }
        if (key == null || !KEY.matcher(key).matches()) {
            throw new IllegalArgumentException("覆盖项的参数键不合法：「" + key + "」");
        }
        if (value == null) {
            throw new IllegalArgumentException("覆盖值不能是 null：" + table + "." + key);
        }
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("覆盖项必须带操作员（没有操作员的覆盖无法追责）：" + table + "." + key);
        }
    }

    /** 供日志与报告用的标识：{@code table.key}。 */
    public String id() {
        return table + "." + key;
    }
}