package com.zyd.game.misc.configparam;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@link ConfigParamStore} 的 JDBC 实现：读 {@code platform_config} 库的两张表
 * （结构见 {@code db/schema/11-platform_config.schema.sql}，口径见 {@code docs/reference/config-strategy/ops-params.md} §9）。
 *
 * <p><b>两条查询、一次合并</b>：先读本环境全部 base，再读本环境<b>未撤销</b>的覆盖，
 * 然后交给 {@link ConfigParamMerger} 合并。
 *
 * <p><b>为什么覆盖只按 {@code IsActive} 过滤（2026-12-10 改）</b>：覆盖不再有到期时刻
 * （理由见 {@link ConfigParamOverride}）。原先的 {@code ExpireAtMs > ?} 条件与内存里的第二次
 * 到期判定都已删除 —— 判据只剩一个「有没有被撤销」，而撤销只有一个写者（GM）。
 * 少一个判据的直接好处是：同一个键不会出现「还没到期 / 刚到 / 已过期」三种状态，
 * 出问题时只需要问「谁撤的」。
 *
 * <p><b>两条查询不在一个事务里</b>（已知边界）：并发的一次 GM 覆盖可能正好落在两次查询之间，
 * 于是本次快照里 base 与覆盖相差一个瞬间。后果只是「这一瞬间哪个生效」可能晚一步看到，
 * 不会读到非法值；要严格一致就得把两次读放进一个事务，但游戏服不开事务（规则第八节），
 * 而运营参数本来就不是强一致数据。覆盖的写入是单行、低频，这个窗口的实际影响可忽略。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态（连接由 {@code DataSource} 给），本类只持有不可变字段，可共享。
 */
public final class JdbcConfigParamStore implements ConfigParamStore {

    private static final String SELECT_BASE =
            "SELECT TableName, ParamKey, ParamValue FROM config_param"
                    + " WHERE Env = ? ORDER BY TableName, ParamKey";

    private static final String SELECT_ACTIVE_OVERRIDES =
            "SELECT TableName, ParamKey, ParamValue, Operator, Reason, CreatedAtMs FROM config_override"
                    + " WHERE Env = ? AND IsActive = 1"
                    + " ORDER BY TableName, ParamKey";

    private final Jdbc jdbc;
    private final String env;

    /**
     * @param jdbc 数据层
     * @param env  环境名（dev/test/prod）；<b>必填</b> —— 不提供「读所有环境」，
     *             那会让 dev 的值被 prod 读到
     */
    public JdbcConfigParamStore(Jdbc jdbc, String env) {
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
    public List<ConfigParamValue> all() {
        List<ConfigParamBase> base = jdbc.query(SELECT_BASE,
                resultSet -> new ConfigParamBase(
                        resultSet.getString(1), resultSet.getString(2), resultSet.getString(3)),
                env);
        List<ConfigParamOverride> overrides = jdbc.query(SELECT_ACTIVE_OVERRIDES,
                JdbcConfigParamStore::toOverride,
                env);
        return ConfigParamMerger.merge(base, overrides);
    }

    private static ConfigParamOverride toOverride(ResultSet resultSet) throws SQLException {
        return new ConfigParamOverride(
                resultSet.getString(1),
                resultSet.getString(2),
                resultSet.getString(3),
                resultSet.getString(4),
                resultSet.getString(5),
                resultSet.getLong(6));
    }
}