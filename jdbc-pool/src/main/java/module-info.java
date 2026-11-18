/**
 * 自有的连接池装配与驱动体检。
 *
 * <p><b>定位</b>：把「怎么把一份连接池配置变成 {@code HikariDataSource}」和「启动前看驱动在不在
 * classpath 上」这两件事集中一处，供游戏服、跨服、压测等所有需要连接池的模块复用。
 * 它<b>不认识</b>任何具体的配置来源（资源库表 / XML / 命令行），调用方把
 * {@code url} / {@code user} / {@code password} / {@code driver} 传进来即可。
 *
 * <p><b>核心行为</b>：驱动类名<b>缺失或加载不到时不强制指定</b>，交给 JDBC 4 的
 * {@code META-INF/services/java.sql.Driver} 自动发现。原因是驱动名常常存在数据库里，
 * 而「要知道驱动名就得先连库、连库又需要驱动名」这条链条本身就不该存在。
 *
 * <p><b>边界</b>：
 * <ul>
 *   <li>不做连接池之外的装配：事务模板、DAO、结果映射是 {@code jdbc-support} 的事；</li>
 *   <li>不改任何配置：体检只记日志，不替调用方改写驱动名（自动改生产配置会让「谁动了配置」无从追溯）；</li>
 *   <li>不绑定日志实现：只用 {@code org.slf4j} 的 API。</li>
 * </ul>
 *
 * <p><b>为什么单独成模块</b>：{@code jdbc-support} 明确「零第三方依赖、不做连接池」，
 * 而本模块必然要拖进 HikariCP 与 commons-beanutils。合成一个模块会让只写两条 SQL 的调用方
 * 也被迫带上一个连接池。
 *
 * <p><b>模块描述符</b>：本模块被 {@code mainserver}（非模块化）与将来的模块化消费方共用，
 * 所以显式声明名字，避免「模块名由 jar 文件名推导」这种改文件名就改模块名的隐式约定。
 * 三个 {@code requires} 的名字都是自动模块名，由 jar 文件名推导：
 * <ul>
 *   <li>{@code HikariCP} —— 来自 {@code HikariCP-2.7.2.jar}，注意<b>没有</b>包名前缀
 *       （2.7.2 的 manifest 里没有 {@code Automatic-Module-Name}，写
 *       {@code com.zaxxer.HikariCP} 会报「找不到模块」）；</li>
 *   <li>{@code commons.beanutils} —— 来自 {@code commons-beanutils-1.9.2.jar}；</li>
 *   <li>{@code org.slf4j} —— slf4j-api 的 manifest 里声明了，与版本无关。</li>
 * </ul>
 * 升级版本后若 jar 文件名变了，要回来改这里；否则失败是「找不到模块」，而不是「版本不对」。
 */
module com.zyd.game.jdbc.pool {

    requires java.sql;

    requires HikariCP;
    requires commons.beanutils;
    requires org.slf4j;

    exports com.zyd.game.jdbc.pool;
}
