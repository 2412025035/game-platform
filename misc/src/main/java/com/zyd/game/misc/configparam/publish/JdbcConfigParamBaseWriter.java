package com.zyd.game.misc.configparam.publish;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.config.params.ParamEntry;
import com.zyd.game.jdbc.Jdbc;

/**
 * {@link ConfigParamBaseWriter} 的 JDBC 实现：写 {@code platform_config} 库的
 * {@code config_param} 与 {@code config_param_publish}
 * （结构见 {@code db/schema/11-platform_config.schema.sql}）。
 *
 * <h2>为什么整批 + 发布记录必须在同一个事务里</h2>
 * 分开写会留下两种自相矛盾的现场：有值没有记录（事后查不到是谁推的）、
 * 有记录没有值（记录说写了 3 行，库里一行没变）。前者只有一次事务，
 * 崩了就是全回滚 —— 与 {@code JdbcConfigParamOverrideWriter} 同一条理由，
 * 而且这里写的是 GM 角色，不是游戏服（游戏服里一条显式事务都不开）。
 *
 * <h2>为什么批次号在事务内分配</h2>
 * {@code max(Version) + 1} 与后面的写入必须在同一事务里看到同一份数据：
 * 先读再写之间若插进另一次发布，两批会拿到同一个号，而行被后一批覆盖 ——
 * 表现是「两条发布记录指向同一批值」。
 *
 * <h2>为什么只更新三个列</h2>
 * {@code ON DUPLICATE KEY UPDATE} 只改 {@code ParamValue / Version / UpdatedAtMs}。
 * 其余列（{@code Env / TableName / ParamKey}）是主键的一部分，不会变；
 * 而「没变的值不写」由调用方保证，见 {@link ConfigParamBaseWriter} 的类注释。
 *
 * <p><b>并发</b>：{@link Jdbc} 无状态，本类只持有不可变字段，可共享。
 * 两次并发发布会在行锁上串行化：结果是「后提交的那批生效」，与直觉一致。
 */
public final class JdbcConfigParamBaseWriter implements ConfigParamBaseWriter {

    private static final String SELECT_BASE =
            "SELECT TableName, ParamKey, ParamValue FROM config_param WHERE Env = ?";

    private static final String SELECT_MAX_VERSION =
            "SELECT COALESCE(MAX(Version), 0) AS V FROM config_param WHERE Env = ?";

    private static final String UPSERT_BASE =
            "INSERT INTO config_param (Env, TableName, ParamKey, ParamValue, Version, UpdatedAtMs)"
                    + " VALUES (?, ?, ?, ?, ?, ?)"
                    + " ON DUPLICATE KEY UPDATE ParamValue = VALUES(ParamValue),"
                    + " Version = VALUES(Version), UpdatedAtMs = VALUES(UpdatedAtMs)";

    /** 按 (Env, 表, 键) 删一行：整表替换时清掉「文件里没有」的旧键。 */
    private static final String DELETE_KEY =
            "DELETE FROM config_param WHERE Env = ? AND TableName = ? AND ParamKey = ?";

    private static final String INSERT_PUBLISH =
            "INSERT INTO config_param_publish"
                    + " (Env, BatchVersion, Source, Digest, RowsParsed, RowsWritten, RowsDeleted,"
                    + " Operator, Reason, CreatedAtMs)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    /** {@code Source} 列宽；超了会被 MySQL 截断或报错，入口先拒。 */
    private static final int MAX_SOURCE = 255;

    /** {@code Reason} 列宽。 */
    private static final int MAX_REASON = 255;

    private final Jdbc jdbc;

    public JdbcConfigParamBaseWriter(Jdbc jdbc) {
        if (jdbc == null) {
            throw new IllegalArgumentException("jdbc 不能是 null");
        }
        this.jdbc = jdbc;
    }

    @Override
    public Map<String, String> currentBase(String env) {
        requireText(env, "环境名");
        List<Map.Entry<String, String>> rows = jdbc.query(SELECT_BASE,
                resultSet -> Map.entry(
                        ConfigParamBaseWriter.baseKey(resultSet.getString(1), resultSet.getString(2)),
                        resultSet.getString(3)),
                env);
        Map<String, String> base = new LinkedHashMap<String, String>(rows.size() * 2);
        for (Map.Entry<String, String> row : rows) {
            base.put(row.getKey(), row.getValue());
        }
        return base;
    }

    @Override
    public long publish(String env, List<ParamEntry> rows, List<Ref> deleteKeys,
                        String source, String digest, int rowsParsed, String operator,
                        String reason, long nowMs) {
        requireText(env, "环境名");
        requireText(operator, "操作员");
        requireText(source, "来源");
        requireText(digest, "摘要");
        if (rows == null) {
            throw new IllegalArgumentException("rows 不能是 null（没有变化时给空列表）");
        }
        if (deleteKeys == null) {
            throw new IllegalArgumentException("deleteKeys 不能是 null（不做整表替换时给空列表）");
        }
        if (rowsParsed < rows.size()) {
            throw new IllegalArgumentException(
                    "解析行数不能少于写入行数（parsed=" + rowsParsed + ", written=" + rows.size() + "）");
        }
        if (source.length() > MAX_SOURCE) {
            throw new IllegalArgumentException(
                    "来源过长（上限 " + MAX_SOURCE + " 字符，实际 " + source.length() + "）");
        }
        if (reason != null && reason.length() > MAX_REASON) {
            throw new IllegalArgumentException(
                    "原因过长（上限 " + MAX_REASON + " 字符，实际 " + reason.length() + "）");
        }

        List<Object[]> batch = new ArrayList<Object[]>(rows.size());
        for (ParamEntry row : rows) {
            if (row == null) {
                throw new IllegalArgumentException("rows 里不能有 null 行");
            }
            batch.add(new Object[] {env, row.table(), row.key(), row.value(), 0L, nowMs});
        }
        List<Object[]> deletes = new ArrayList<Object[]>(deleteKeys.size());
        for (Ref key : deleteKeys) {
            if (key == null) {
                throw new IllegalArgumentException("deleteKeys 里不能有 null");
            }
            deletes.add(new Object[] {env, key.table(), key.key()});
        }

        return jdbc.inTransaction(tx -> {
            long maxVersion = tx.queryLong(SELECT_MAX_VERSION, env).orElse(0L);
            long version = Math.max(nowMs, maxVersion + 1);
            for (Object[] args : batch) {
                // 批次号在同一事务里才确定，所以逐条补进去（行数是几十到几百，不是热点路径）。
                args[4] = version;
            }
            if (!batch.isEmpty()) {
                tx.batch(UPSERT_BASE, batch);
            }
            if (!deletes.isEmpty()) {
                // 先写后删（或反过来都不会交错）：deleteKeys 里不会出现 file 里的键，
                // 两者是互补集合，见 ConfigParamBaseWriter#publish 的说明。
                tx.batch(DELETE_KEY, deletes);
            }
            tx.update(INSERT_PUBLISH, env, version, source, digest, rowsParsed, rows.size(),
                    deletes.size(), operator, reason == null ? "" : reason, nowMs);
            return version;
        });
    }

    /**
     * 差量比较用的键：见 {@link ConfigParamBaseWriter#baseKey(String, String)}。
     *
     * <p>保留这个方法只是为了让同包的用例读起来短一些；生产代码请直接用接口上的那个。
     */
    static String keyOf(String table, String key) {
        return ConfigParamBaseWriter.baseKey(table, key);
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + "不能为空");
        }
    }
}
