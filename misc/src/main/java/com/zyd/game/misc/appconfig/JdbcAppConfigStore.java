package com.zyd.game.misc.appconfig;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@link AppConfigStore} 的 JDBC 实现：读 {@code platform_config} 库的
 * {@code app_config} 与 {@code app_config_version}（结构见 {@code db/schema/11-platform_config.schema.sql}）。
 *
 * <h2>为什么按 {@code Env} 过滤</h2>
 * 每个实例绑定一个环境，<b>没有</b>「读所有环境」的入口 —— 那会让 dev 的值被 prod 读到，
 * 而这种错误在日志里看起来完全正常。
 *
 * <h2>为什么读出来的值是原文</h2>
 * 存储层不猜类型：{@link AppConfigEntry.ValueType} 跟着值一起存，解释权在读取方。
 * 唯一的例外是 {@code Scope}/{@code ValueType} 两列必须能解析（解析不了就是数据坏了，
 * 直接抛让启动失败，而不是静默当成 STRING/BIZ）。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态（连接由 {@code DataSource} 给），本类只持有不可变字段，可共享。
 */
public final class JdbcAppConfigStore implements AppConfigStore {

    private static final String SELECT_ALL =
            "SELECT Scope, GroupName, AppKey, AppValue, ValueType, RestartRequired,"
                    + " UpdatedBy, Reason, UpdatedAtMs, Version"
                    + " FROM app_config WHERE Env = ?"
                    + " ORDER BY Scope, GroupName, AppKey";

    private static final String SELECT_VERSION =
            "SELECT Version FROM app_config_version WHERE Env = ?";

    private final Jdbc jdbc;
    private final String env;

    /**
     * @param jdbc 数据层
     * @param env  环境名（dev/test/prod）；<b>必填</b>
     */
    public JdbcAppConfigStore(Jdbc jdbc, String env) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能是 null");
        }
        if (env == null || env.isBlank()) {
            throw new IllegalArgumentException("环境名不能为空（不提供「读所有环境」）");
        }
        this.jdbc = jdbc;
        this.env = env;
    }

    @Override
    public List<AppConfigEntry> all() {
        return jdbc.query(SELECT_ALL, rs -> toEntry(rs), env);
    }

    @Override
    public long version() {
        return jdbc.queryOne(SELECT_VERSION, rs -> rs.getLong(1), env).orElse(0L);
    }

    private AppConfigEntry toEntry(ResultSet rs) throws SQLException {
        return new AppConfigEntry(
                env,
                AppConfigEntry.Scope.parse(rs.getString(1)),
                rs.getString(2) == null ? "" : rs.getString(2),
                rs.getString(3),
                rs.getString(4),
                AppConfigEntry.ValueType.parse(rs.getString(5)),
                rs.getInt(6) != 0,
                rs.getString(7),
                rs.getString(8),
                rs.getLong(9),
                rs.getLong(10));
    }

    /** 环境名（日志/报告用）。 */
    public String env() {
        return env;
    }
}
