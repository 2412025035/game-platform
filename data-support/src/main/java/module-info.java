/**
 * 数据访问层（自有）：<b>JDBC 薄封装 + 连接池装配 + Redis 客户端</b>。
 *
 * <p><b>定位</b>：游戏服、跨服、发布进程、压测共用的数据层。三个包各管一件事：
 * <ul>
 *   <li>{@code com.zyd.game.jdbc}：连接、参数绑定、结果映射、事务回调、异常翻译（只用 {@code java.sql}）；</li>
 *   <li>{@code com.zyd.game.jdbc.pool}：把一份池配置变成 {@code HikariDataSource}，以及建池前的驱动体检；</li>
 *   <li>{@code com.zyd.game.redis}：节点表、连接池、六条命令、跨进程锁。</li>
 * </ul>
 *
 * <p><b>边界</b>：不认识任何配置来源（资源库 / XML / 命令行）—— 连接由 {@code DataSource} 给，
 * Redis 节点由 {@code RedisNodeSpec} 给；「读哪张表、怎么解析」留在消费方。
 * 不绑定日志实现（只用 slf4j-api），不带 JDBC 驱动（由部署方自备）。
 *
 * <p><b>为什么是一个模块</b>（2026-11-19 由 `jdbc-support` / `jdbc-pool` / `redis-support` 合并）：
 * 三者都是数据层操作，拆分会让每个消费方声明三行依赖、IDE 模块树拉成一长串；
 * 包名保持不变，所以消费方只改 artifactId。
 *
 * <p><b>模块描述符</b>：本模块被 {@code mainserver}（非模块化）与 {@code misc}（具名模块）共用，
 * 所以显式声明名字。{@code requires} 的名字：
 * <ul>
 *   <li>{@code HikariCP} —— 来自 {@code HikariCP-2.7.2.jar}，由文件名推导（该 jar 的 manifest
 *       没有 {@code Automatic-Module-Name}）；升版本后若文件名变了要回来改；</li>
 *   <li>{@code commons.beanutils} —— 来自 {@code commons-beanutils-1.9.2.jar}；</li>
 *   <li>{@code jedis} —— 来自 {@code jedis-2.7.2.jar}；</li>
 *   <li>{@code org.slf4j} —— slf4j-api 的 manifest 里声明了，与版本无关。</li>
 * </ul>
 */
module com.zyd.game.data {

    requires java.sql;
    requires java.logging;

    requires HikariCP;
    requires commons.beanutils;
    requires jedis;
    requires org.slf4j;

    exports com.zyd.game.jdbc;
    exports com.zyd.game.jdbc.pool;
    exports com.zyd.game.redis;
}
