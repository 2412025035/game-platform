/**
 * 纯 JDBC 之上的数据访问工具（连接、查询、事务）。
 *
 * <p><b>定位</b>：本模块<b>只做 JDBC 操作</b>，不含任何领域语义 —— 不认识"用户""配置""战区"，
 * 也不决定连哪个库。连接由调用方的组合根提供（{@link com.zyd.game.jdbc.DriverManagerDataSource}），
 * SQL 与列顺序由调用方写（见 {@link com.zyd.game.jdbc.RowMapper} 的说明）。
 *
 * <p><b>为什么单独成模块</b>：它被"发布进程""跨服消费者""游戏服"共用，而这三者都不该被拖进
 * 某个服的业务包。同时它<b>零第三方依赖</b>（只用 {@code java.sql}），所以谁依赖它都不会被传染。
 *
 * <p><b>边界</b>：
 * <ul>
 *   <li>不建连接池：{@link com.zyd.game.jdbc.DriverManagerDataSource} 每次 {@code getConnection()} 都新建连接，
 *       适合"低频、短事务"（发布、配置刷新）；游戏服的高频路径仍用它自己的池。</li>
 *   <li>不做重试与超时策略：那是调用方的事（不同场景的判据不同，见 {@code UserOnlineSaveRetryQueue}）。</li>
 *   <li>不吞异常：{@link com.zyd.game.jdbc.DataAccessException} 带上 SQL 与参数，便于定位。</li>
 * </ul>
 *
 * <p><b>并发</b>：{@link com.zyd.game.jdbc.Jdbc} 无可变状态（只持有 {@code DataSource}），可安全共享；
 * 事务语义见 {@link com.zyd.game.jdbc.Tx} 与 {@link com.zyd.game.jdbc.Jdbc#inTransaction}。
 *
 * <p><b>模块描述符</b>：2026-11-12 补上 {@code module-info}（此前是普通 jar）。原因是
 * {@code misc} 要用 {@code jdbc-support} 做配置读取，而 {@code misc} 是具名模块 ——
 * 具名模块 {@code requires} 一个 jar 时，那个 jar 的模块名由文件名推导（{@code jdbc-support-1.0.0.jar}
 * → {@code jdbc.support}），改文件名就会改模块名，是脆弱的隐式契约。显式声明后它叫
 * {@code com.zyd.game.jdbc}，与其它模块同一套命名。
 */
module com.zyd.game.jdbc {

    requires java.sql;
    requires java.logging;

    exports com.zyd.game.jdbc;
}
