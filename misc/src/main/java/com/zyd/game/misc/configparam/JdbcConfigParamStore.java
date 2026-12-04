package com.zyd.game.misc.configparam;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.function.LongSupplier;

import com.zyd.game.jdbc.Jdbc;

/**
 * {@link ConfigParamStore} 的 JDBC 实现：读 {@code platform_config} 库的两张表
 * （结构见 {@code db/schema/11-platform_config.schema.sql}，口径见 {@code docs/config-strategy.md} §9）。
 *
 * <p><b>两条查询、一次合并</b>：先读本环境全部 base，再读本环境<b>未撤销且未到期</b>的覆盖，
 * 然后交给 {@link ConfigParamMerger} 合并。过滤条件放在 SQL 里（{@code IsActive = 1 AND
 * ExpireAtMs > ?}），合并时再判一次到期 —— 两个条件都要满足：{@code IsActive} 表达「被人撤销」，
 * {@code ExpireAtMs} 表达「自然到期」。
 *
 * <p><b>为什么在 SQL 里就过滤掉过期覆盖</b>：覆盖表只增不改，历史行会一直累积；
 * 全量读回来再在内存里丢，等于让每次读参数都拖着所有历史。注意这**不**意味着可以依赖
 * {@code IsActive} 被及时刷成 0 —— 到期判定仍然按 {@code ExpireAtMs} 做，两处判据一致。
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
            "SELECT TableName, ParamKey, ParamValue, Operator, Reason, ExpireAtMs FROM config_override"
                    + " WHERE Env = ? AND IsActive = 1 AND ExpireAtMs > ?"
                    + " ORDER BY TableName, ParamKey";

    private final Jdbc jdbc;
    private final String env;
    private final LongSupplier clock;

    /**
     * 用系统时钟判定到期。
     *
     * @param jdbc 数据层
     * @param env  环境名（dev/test/prod）；<b>必填</b> —— 不提供「读所有环境」，
     *             那会让 dev 的值被 prod 读到
     */
    public JdbcConfigParamStore(Jdbc jdbc, String env) {
        this(jdbc, env, System::currentTimeMillis);
    }

    /**
     * 指定时钟（用例要固定时间；生产用上一个构造）。
     *
     * @param jdbc  数据层
     * @param env   环境名
     * @param clock 到期判定用的时钟（epoch 毫秒）
     */
    public JdbcConfigParamStore(Jdbc jdbc, String env, LongSupplier clock) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能是 null");
        }
        if (env == null || env.isBlank()) {
            throw new IllegalArgumentException("环境名不能为空（不提供「读所有环境」）");
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock 不能是 null");
        }
        this.jdbc = jdbc;
        this.env = env;
        this.clock = clock;
    }

    @Override
    public List<ConfigParamValue> all() {
        long nowMs = clock.getAsLong();
        List<ConfigParamBase> base = jdbc.query(SELECT_BASE,
                resultSet -> new ConfigParamBase(
                        resultSet.getString(1), resultSet.getString(2), resultSet.getString(3)),
                env);
        List<ConfigParamOverride> overrides = jdbc.query(SELECT_ACTIVE_OVERRIDES,
                JdbcConfigParamStore::toOverride,
                env, nowMs);
        return ConfigParamMerger.merge(base, overrides, nowMs);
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
