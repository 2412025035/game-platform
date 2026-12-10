package com.zyd.game.misc.configparam;

/**
 * <b>一条 GM 覆盖</b>：{@code config_override} 里的一行。
 *
 * <h2>为什么没有「到期时刻」（2026-12-10 改）</h2>
 * 覆盖一律<b>长期生效，只有显式撤销才结束</b>。原先设计了「到期自动失效」，
 * 实践中它带来的问题比解决的多：
 * <ul>
 * <li>同一个键可能同时存在「还没到期的旧覆盖」与「刚写的覆盖」，谁是当前值要靠时间判断，
 * 出问题时第一反应是查时间而不是查人；</li>
 * <li>「到期了但没人知道」与「撤销了」在日志里看不出区别，追责链断掉；</li>
 * <li>救火时写的 24 小时覆盖，往往第二天还得再写一遍 —— 因为真正的修复还没上线。</li>
 * </ul>
 * 代价是「忘了撤销」：所以 {@link #createdAtMs} 必须留下，GM 列表要显示「已生效多久」
 * （{@code GmConfigParamView} 的 {@code overrideAgeMs}），并且每次改动都进审计。
 *
 * <p><b>为什么带操作员与原因</b>：读取方要能回答「这个值是谁在什么时候改的」。
 * 只有值没有来源时，线上出现异常值只能靠猜。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param table       配置表逻辑名
 * @param key         参数键
 * @param value       覆盖值
 * @param operator    操作员（GM 账号）
 * @param reason      为什么改（工单号/说明），可为空串
 * @param createdAtMs 覆盖写入时刻（epoch 毫秒）；用于显示「已生效多久」与审计对齐
 */
public record ConfigParamOverride(
        String table,
        String key,
        String value,
        String operator,
        String reason,
        long createdAtMs) {

    public ConfigParamOverride {
        if (table == null || table.isBlank()) {
            throw new IllegalArgumentException("覆盖项的配置表名不能为空");
        }
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("覆盖项的参数键不能为空：" + table);
        }
        if (value == null) {
            throw new IllegalArgumentException("覆盖值不能是 null：" + table + "." + key);
        }
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("覆盖项必须带操作员（没有操作员的覆盖无法追责）：" + table + "." + key);
        }
        if (createdAtMs < 0) {
            throw new IllegalArgumentException(
                    "覆盖项的写入时刻不能为负（epoch 毫秒）：" + table + "." + key + " = " + createdAtMs);
        }
    }
}