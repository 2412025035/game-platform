package com.zyd.game.jdbc;

import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * <b>「能执行一条带参 SQL」的最小能力</b>：仓储与路由只依赖它，不依赖连接池。
 *
 * <p><b>为什么要有这个接口</b>：物品仓储（{@code ItemSnapshotSource}）已经按分片路由取数据层，
 * 但数据层的类型被钉成了 {@link Jdbc}（{@code final}，只能由 {@link javax.sql.DataSource} 构造）。
 * 而游戏服还有另一套已经跑通的取库方式 —— {@code DbManager} 按库组/分片键给出
 * {@code Db}（{@code executeCommand} / {@code executeQueryObjectList}）。两套能力做的是同一件事，
 * 却没有公共类型，于是「按库组分片」只能再写一份仓储。
 *
 * <p>本接口就是那个公共类型：{@link Jdbc} 直接实现它；{@code mainserver} 的
 * {@code DbSqlExecutor} 用 {@code Db} 实现它。仓储只认本接口，换数据层不动仓储。
 *
 * <p><b>为什么不含 {@code inTransaction} 与 {@code insertAndReturnId}</b>：
 * <ul>
 *   <li>游戏服<b>不开显式事务</b>（{@code .github/copilot-instructions.md} §八），
 *       把它放进公共接口等于给「随便包一个事务」开了口子；</li>
 *   <li>{@code insertAndReturnId} 依赖「同一条连接上紧接着取 {@code LAST_INSERT_ID()}」，
 *       而 {@code Db} 的公开面只有「执行一条语句」，无法保证这一点 ——
 *       放进接口就会逼出一个撒谎的实现（返回 0 或另借连接）。需要它的地方继续用
 *       {@link Jdbc#insertAndReturnId(String, Object...)}。</li>
 * </ul>
 *
 * <p><b>异常语义由实现决定</b>：{@link Jdbc} 抛 {@link DataAccessException}；
 * {@code DbSqlExecutor} 抛 {@link IllegalStateException}（{@code JdbcDb} 的既有约定）。
 * 调用方只应依赖「失败会抛」，不要按具体类型分支 —— 那是实现细节。
 *
 * <p><b>并发</b>：实现必须线程安全（每次调用自己借还连接）。
 */
public interface SqlExecutor {

    /** 查询全部行并逐行映射；没有行返回空列表（不返回 {@code null}）。 */
    <T> List<T> query(String sql, RowMapper<T> mapper, Object... args);

    /** 查询第一行；没有行返回 {@link Optional#empty()}。 */
    <T> Optional<T> queryOne(String sql, RowMapper<T> mapper, Object... args);

    /** 单列 {@code long}；没有行时为空（{@code COUNT(*)} 会返回 0，不会空）。 */
    OptionalLong queryLong(String sql, Object... args);

    /** 单列字符串；没有行或该列为 NULL 时为空。 */
    Optional<String> queryString(String sql, Object... args);

    /** 执行一条更新语句，返回影响行数。 */
    int update(String sql, Object... args);

    /** 批量执行（每条一组参数），返回驱动的原始计数。 */
    int[] batch(String sql, List<Object[]> batchArgs);
}
