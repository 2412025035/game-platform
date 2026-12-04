package com.zyd.game.misc.configparam.publish;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@link ConfigParamOverrideWriter} 的 JDBC 实现：写 {@code platform_config} 库的
 * {@code config_override}（结构见 {@code db/schema/11-platform_config.schema.sql}）。
 *
 * <p><b>为什么这两条语句必须在一个事务里</b>：{@code override} 是「先把旧的置 0，再插新的」。
 * 分开执行时，中间崩溃会留下「旧的已撤销、新的没写进去」——该键静默回到 base 值，
 * 而 GM 页面通常已经回了「已保存」，于是下一次排查从「GM 说改了、游戏里没变」开始。
 * GM 不是游戏服，{@code inTransaction} 正是给这类角色用的（游戏服里一条事务都不要开）。
 *
 * <p><b>为什么不在 SQL 里用唯一索引挡住「两条生效覆盖」</b>：MySQL 5.7 没有部分索引
 * （只对 {@code IsActive = 1} 的行建唯一约束），所以这条约束只能靠写入路径保证。
 * 越界的检测手段是 {@code db/schema/11-platform_config.schema.sql} 末尾的校验 SQL。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态，本类只持有不可变字段，可共享。两个 GM 同时改同一个键时，
 * 两次事务会串行化到行锁上，结果是「后提交的那条生效、先提交的被撤销」——
 * 与「最后一次操作生效」的直觉一致；不会出现两条都生效。
 */
public final class JdbcConfigParamOverrideWriter implements ConfigParamOverrideWriter {

    private static final String REVOKE_ACTIVE =
            "UPDATE config_override SET IsActive = 0"
                    + " WHERE Env = ? AND TableName = ? AND ParamKey = ? AND IsActive = 1";

    private static final String INSERT_OVERRIDE =
            "INSERT INTO config_override"
                    + " (Env, TableName, ParamKey, ParamValue, Operator, Reason, CreatedAtMs, ExpireAtMs, IsActive)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1)";

    private final Jdbc jdbc;

    public JdbcConfigParamOverrideWriter(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能是 null");
        }
        this.jdbc = jdbc;
    }

    @Override
    public int override(String env, String table, String key, String value,
                        String operator, String reason, long nowMs, long expireAtMs) {
        requireText(env, "环境名");
        requireText(table, "配置表名");
        requireText(key, "参数键");
        requireText(operator, "操作员");
        if (value == null) {
            throw new IllegalArgumentException("覆盖值不能是 null（空串是合法的值）");
        }
        if (expireAtMs <= nowMs) {
            // 写一条已经过期的覆盖没有任何意义，而且它会被读取侧立刻忽略 ——
            // 那种「保存成功但没生效」最难查，所以在入口就拒掉。
            throw new IllegalArgumentException(
                    "到期时刻必须晚于当前时刻（now=" + nowMs + ", expireAtMs=" + expireAtMs + "）");
        }
        return jdbc.inTransaction(tx -> {
            int revoked = tx.update(REVOKE_ACTIVE, env, table, key);
            tx.update(INSERT_OVERRIDE, env, table, key, value, operator,
                    reason == null ? "" : reason, nowMs, expireAtMs);
            return revoked;
        });
    }

    @Override
    public int revoke(String env, String table, String key) {
        requireText(env, "环境名");
        requireText(table, "配置表名");
        requireText(key, "参数键");
        return jdbc.update(REVOKE_ACTIVE, env, table, key);
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + "不能为空");
        }
    }
}
