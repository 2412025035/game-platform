package com.zyd.game.misc.configparam;

/**
 * <b>一条 GM 覆盖</b>：{@code config_override} 里的一行。
 *
 * <p><b>为什么覆盖一定带到期时刻</b>：临时改动的价值在于「到期自动失效」。
 * 允许永久覆盖，等于让一次救火变成永久的第二套配置，而没人会记得回来撤销它
 * （表结构里 {@code ExpireAtMs} 因此<b>没有默认值</b>，「永不到期」必须是显式写下的数）。
 *
 * <p><b>为什么带操作员与原因</b>：读取方要能回答「这个值是谁在什么时候改的」。
 * 只有值没有来源时，线上出现异常值只能靠猜。
 *
 * <p><b>并发</b>：不可变。
 *
 * @param table      配置表逻辑名
 * @param key        参数键
 * @param value      覆盖值
 * @param operator   操作员（GM 账号）
 * @param reason     为什么改（工单号/说明），可为空串
 * @param expireAtMs 到期时刻（epoch 毫秒）
 */
public record ConfigParamOverride(
        String table,
        String key,
        String value,
        String operator,
        String reason,
        long expireAtMs) {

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
        if (expireAtMs <= 0) {
            throw new IllegalArgumentException(
                    "覆盖项必须带到期时刻（epoch 毫秒 > 0）：" + table + "." + key);
        }
    }

    /**
     * 在给定时刻是否生效。
     *
     * <p>判据是 {@code expireAtMs > nowMs}（到期那一刻即失效）。调用方还应保证它来自
     * {@code IsActive = 1} 的行 —— 两个条件都要满足：{@code IsActive} 表达「被人撤销」，
     * {@code ExpireAtMs} 表达「自然到期」，缺一个就会把已撤销或已过期的覆盖当成生效。
     */
    public boolean isActiveAt(long nowMs) {
        return expireAtMs > nowMs;
    }
}
