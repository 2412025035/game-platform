package com.zyd.game.sql.console;

import java.util.List;

/**
 * <b>「对某个连接执行 SQL」的抽象</b>：控制台业务层只认这个接口，不认 JDBC。
 *
 * <h2>为什么要抽象</h2>
 * 用例要验证路由、JSON 形状、历史与导出，而这些都不需要一个真实数据库。
 * 把 JDBC 藏到 {@link JdbcSqlSessions} 后面，测试用一个假实现就能覆盖上层全部逻辑；
 * 真实连库的部分只能靠手工验证（本机起一个库跑几条语句）。
 *
 * <h2>会话语义</h2>
 * 一个 {@code profileId} 对应<b>一条常驻连接</b>：{@code SET} 的会话变量、{@code START TRANSACTION}
 * 之后的未提交事务都保留到断开为止。这是 SQL 控制台应有的行为，也是「快速」的来源
 * （不必每次点执行都重新握手）。
 *
 * <h2>并发</h2>
 * 实现必须保证<b>同一个 {@code profileId} 上的调用串行</b>（同一条连接不能并发使用），
 * 不同 {@code profileId} 之间可以并行。
 */
public interface SqlSessions extends AutoCloseable {

    /** 连接成功后的可展示信息。 */
    record ConnectInfo(String database, String server) {
    }

    /** 一次批量执行的结果（不含 resultId —— 那是业务层分配的）。 */
    record Execution(List<StatementResult> statements, String database, long elapsedMs,
                     int failedIndex, String error) {
    }

    /**
     * 流式导出的回调：JDBC 层每读到一行就交给它，内存里不保留整张结果集。
     *
     * <p>{@link #start} 在语句成功执行、拿到第一个结果集之后调用一次（此时才敢发 HTTP 头：
     * 之前失败还能改成 400）；{@link #row} 每行一次。回调抛 {@code IOException}（客户端断开）
     * 会中止读取并关闭结果集。
     */
    interface CsvStream {

        /** 第一个结果集的列名。 */
        void start(List<String> columns) throws java.io.IOException;

        /** 一行；单元格可以是 {@code null}。 */
        void row(List<String> cells) throws java.io.IOException;
    }

    /** 建立（或复用）连接。 */
    ConnectInfo connect(ConnectionProfile profile);

    /** 断开并释放；未连接时静默返回。 */
    void disconnect(String profileId);

    /** 当前是否连着（连接已被服务端断开时返回 {@code false} 并顺手清理）。 */
    boolean isConnected(String profileId);

    /** 当前库名；未连接或取不到时返回空串。 */
    String currentDatabase(String profileId);

    /**
     * 执行一段 SQL 文本（可含多条语句）。
     *
     * @param maxRows        每个结果集最多取多少行（超过的部分标记 {@code truncated}）
     * @param timeoutSeconds 单条语句的超时；{@code 0} = 不限制
     * @throws IllegalStateException    未连接或连接已失效
     * @throws IllegalArgumentException 没有可执行的语句
     */
    Execution execute(String profileId, String sql, int maxRows, int timeoutSeconds);

    /**
     * 以流式方式执行一条<b>查询</b>，把第一个结果集逐行交给 {@code sink}。
     *
     * <p>与 {@link #execute} 的区别：这里不设行数上限、不在客户端缓存整个结果集
     * （驱动侧开流式读取），所以导出一张百万行的表也不会把堆吃满。
     * 只接受查询语句：{@code UPDATE}/{@code DELETE} 重放会第二次改数据。
     *
     * @throws IllegalStateException    未连接、连接失效或执行失败
     * @throws IllegalArgumentException 这条语句没有查询结果
     */
    void stream(String profileId, String sql, CsvStream sink) throws java.io.IOException;

    /** 关闭全部连接（进程退出时调用）。 */
    @Override
    void close();
}
