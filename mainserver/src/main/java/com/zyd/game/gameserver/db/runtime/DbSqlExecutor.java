package com.zyd.game.gameserver.db.runtime;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

import com.zyd.game.jdbc.RowMapper;
import com.zyd.game.jdbc.SqlExecutor;

/**
 * <b>把 {@link Db} 适配成 {@link SqlExecutor}</b>：让按「库组 + 分片键」取到的库
 * 能直接喂给 {@code ItemSnapshotSource} 这类只认「执行一条带参 SQL」的仓储。
 *
 * <h2>为什么需要它</h2>
 * 游戏服有两套取库方式：物品库自己的 {@code ItemStoreConfig}（一个 JDBC URL → {@link SqlExecutor} 的实现
 * {@code Jdbc}），与工作区配置里的 {@link DbManager}（库组 → {@link Db}）。两者的能力重叠，
 * 但类型不同，于是「按库组分片」一直接不上仓储。本类把后者适配成前者，
 * 仓储侧不需要知道「分片算法是什么」。
 *
 * <h2>语义映射（逐条对齐 {@code Jdbc}）</h2>
 * <ul>
 *   <li>{@code query} → {@code Db.executeQueryObjectList}；没有行返回空列表；</li>
 *   <li>{@code queryOne} → {@code Db.executeQueryObject}；没有行返回 {@link Optional#empty()}；</li>
 *   <li>{@code queryLong} / {@code queryString} → 单列转换器，没有行返回空；</li>
 *   <li>{@code update} → {@code Db.executeCommand}；返回影响行数；</li>
 *   <li>{@code batch} → {@code Db.executeCommand(sql, Collection)}；空集合返回空数组
 *       （与 {@code JdbcDb} 一致，不抛）。</li>
 * </ul>
 *
 * <p><b>异常类型与 {@code Jdbc} 不同</b>：{@link JdbcDb} 把 {@link SQLException} 包成
 * {@link IllegalStateException}（消息带库名与 SQL、不带参数值），而 {@code Jdbc} 抛
 * {@code DataAccessException}。这是两层的既有约定，本类不做翻译 —— 翻译会把
 * 「哪个库失败」这条定位信息丢掉。调用方只应依赖「失败会抛」。
 *
 * <p><b>没有 {@code insertAndReturnId}</b>：那需要「同一条连接上紧接着取
 * {@code LAST_INSERT_ID()}」，而 {@link Db} 的公开面只有「执行一条语句」。
 * 需要它的地方继续用 {@code Jdbc}（见 {@link SqlExecutor} 的类注释）。
 *
 * <p><b>并发</b>：无状态（只持有 {@link Db}，它自己每次借还连接），线程安全。
 */
public final class DbSqlExecutor implements SqlExecutor {

    private final Db db;

    /**
     * @param db 目标库（不能为 {@code null}）
     */
    public DbSqlExecutor(Db db) {
        this.db = Objects.requireNonNull(db, "db 不能为 null（路由解析出来的库不存在时，先修路由）");
    }

    /** 被适配的库（排障用：日志里能直接看出「这条 SQL 落到哪个库」）。 */
    public Db db() {
        return db;
    }

    @Override
    public <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
        return db.executeQueryObjectList(sql, params(args), new ResultSetConvertor<T>() {
            @Override
            public T convert(ResultSet rs) throws SQLException {
                return mapper.map(rs);
            }
        });
    }

    @Override
    public <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args) {
        T value = db.executeQueryObject(sql, params(args), new ResultSetConvertor<T>() {
            @Override
            public T convert(ResultSet rs) throws SQLException {
                return mapper.map(rs);
            }
        });
        return Optional.ofNullable(value);
    }

    @Override
    public OptionalLong queryLong(String sql, Object... args) {
        Long value = db.executeQueryObject(sql, params(args), ResultSetConvertor.LONG);
        return value == null ? OptionalLong.empty() : OptionalLong.of(value);
    }

    @Override
    public Optional<String> queryString(String sql, Object... args) {
        return Optional.ofNullable(db.executeQueryObject(sql, params(args), ResultSetConvertor.STRING));
    }

    @Override
    public int update(String sql, Object... args) {
        return db.executeCommand(sql, params(args));
    }

    @Override
    public int[] batch(String sql, List<Object[]> batchArgs) {
        if (batchArgs == null || batchArgs.isEmpty()) {
            // 与 JdbcDb 同语义：空批不借连接、不抛
            return new int[0];
        }
        return db.executeCommand(sql, batchArgs);
    }

    /** {@code Db} 用 {@code null} 表示「没有参数」，空数组按同义处理。 */
    private static Object[] params(Object[] args) {
        return args == null || args.length == 0 ? null : args;
    }

    @Override
    public String toString() {
        return "DbSqlExecutor[" + db.getName() + "]";
    }
}
