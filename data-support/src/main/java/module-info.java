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
 *   <li>{@code com.zaxxer.hikari} —— <b>2026-12-25 起</b>来自 {@code HikariCP-7.1.0.jar}
 *       （2026-11-30 起为 6.3.3）：
 *       该版本已带 {@code module-info.class}，模块名是<b>显式声明</b>的 {@code com.zaxxer.hikari}。
 *       而 2.7.2 是自动模块，名字由<b>文件名</b>推导成 {@code HikariCP} ——
 *       这就是「按文件名推导」与「显式声明」的差别：升版本改了这一行，否则报
 *       「找不到模块: com.zaxxer.hikari」（报错点在 module-info，与"依赖没下下来"极像）；</li>
 *   <li>{@code redis.clients.jedis} —— <b>2026-12-25 起</b>来自 {@code jedis-8.0.2.jar}
 *       （2026-11-30 起为 5.2.0）：
 *       该版本 manifest 里声明了 {@code Automatic-Module-Name: redis.clients.jedis}；
 *       2.7.2 时是按文件名推导出来的 {@code jedis}。升版本后名字变了，这里必须跟着改；</li>
 *   <li>{@code org.slf4j} —— slf4j-api 的 manifest 里声明了，与版本无关；</li>
 *   <li>{@code com.zyd.game.base.util} —— base-util 的显式模块名（字符串转换 Converts 用它）。</li>
 * </ul>
 * 判据：改这些构件的版本后，先用 JDK 的 jar 工具以 describe-module 方式读该 jar 看模块名，
 * 再决定要不要动这里 —— 名字对不上是编译错误，不是运行期问题，但报错位置很误导。
 */
module com.zyd.game.data {

    requires java.sql;
    requires java.logging;

    requires com.zaxxer.hikari;
    requires redis.clients.jedis;
    requires org.slf4j;
    requires com.zyd.game.base.util;

    exports com.zyd.game.jdbc;
    exports com.zyd.game.jdbc.pool;
    exports com.zyd.game.redis;
}
