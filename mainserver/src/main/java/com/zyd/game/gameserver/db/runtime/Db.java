package com.zyd.game.gameserver.db.runtime;

import java.util.ArrayList;
import java.util.Collection;

/**
 * 一个库（一个连接池）的<b>查询门面</b>：与外部 {@code dbconnector.Db} 的<b>已用子集</b>一一对应。
 *
 * <p><b>定位</b>：退出外部数据库访问层（{@code dbconnector}）的 S3 产物。业务代码只通过它发 SQL，
 * 拿到的实例来自 {@link DbManager}（按库组与分片键选出来）。
 *
 * <p><b>为什么只有这些方法</b>：全工程实测只用到
 * {@code executeCommand} / {@code executeQuery(…RowVisitor)} / {@code executeQueryObject(List)} /
 * {@code getMasterDbCommands}（{@code executeQueryTable} 与事务命令 0 次调用）。
 * 多出来的方法会让人以为「有事务可用」，而游戏服的约定是<b>不开显式事务</b>（单语句自动提交）。
 *
 * <p><b>主从</b>：本工程只连主库，{@link #getMasterDbCommands()} 返回 {@code this} ——
 * 保留这个方法只是为了让调用点的写法与替换前一致。
 *
 * <p><b>失败语义</b>：SQL 异常一律包成 {@link IllegalStateException}（带 SQL 与库名），
 * 不返回空集合、不吞异常。{@code executeQueryObject} 没有行时返回 {@code null}（不是抛）。
 *
 * <p><b>并发</b>：实现必须线程安全（每次调用自己借连接）；见 {@link JdbcDb}。
 */
public interface Db {

    /** 库别名（{@code LogicDbSource.AliasName}），用于日志与排障。 */
    String getName();

    /** 执行一条更新语句，返回影响行数。 */
    int executeCommand(String sql);

    /** 带参数执行更新语句，返回影响行数。 */
    int executeCommand(String sql, Object[] params);

    /** 批量执行（每条一组参数），返回 {@code Statement.executeBatch()} 的原始计数（与替换前一致）。 */
    int[] executeCommand(String sql, Collection<Object[]> paramsCollection);

    /** 遍历全部行，返回行数。 */
    int executeQuery(String sql);

    /** 逐行回调，返回行数。 */
    int executeQuery(String sql, RowVisitor rowVisitor);

    /** 带参数逐行回调，返回行数。 */
    int executeQuery(String sql, Object[] params, RowVisitor rowVisitor);

    /** 取第一行转成对象；没有行返回 {@code null}。 */
    <T> T executeQueryObject(String sql, ResultSetConvertor<T> convertor);

    /** 带参数版本。 */
    <T> T executeQueryObject(String sql, Object[] params, ResultSetConvertor<T> convertor);

    /** 取全部行转成对象列表（返回 {@code ArrayList}，与替换前一致）。 */
    <T> ArrayList<T> executeQueryObjectList(String sql, ResultSetConvertor<T> convertor);

    /** 带参数版本。 */
    <T> ArrayList<T> executeQueryObjectList(String sql, Object[] params, ResultSetConvertor<T> convertor);

    /** 本工程只连主库，返回 {@code this}。 */
    Db getMasterDbCommands();
}
