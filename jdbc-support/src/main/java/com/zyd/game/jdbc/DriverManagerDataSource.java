package com.zyd.game.jdbc;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Objects;
import java.util.logging.Logger;

import javax.sql.DataSource;

/**
 * <b>最简 {@link DataSource}：每次 {@code getConnection} 都新建一条连接，不做池化</b>。
 *
 * <p><b>定位</b>：内部实现。存在的理由只有一个 —— 常驻进程（发布角色的启动器
 * {@code com.zyd.game.rpc.warzone.publish.WarZonePublishProcess}）需要一个 {@code DataSource}，
 * 而本工程不为这一件事引入第三方连接池：许可与依赖面都不划算（见本模块 pom 的说明），
 * 而「每次都新建连接」对「60 秒一轮、每轮几条查询」的发布角色完全够用。
 *
 * <p><b>它不是池，也不要当池用</b>：{@code getConnection} 每次都真的建连接（TCP + 认证 + 会话初始化）。
 * 接到「每条消息都查一次库」的路径上时，现象不是报错，而是<b>数据库连接数随 QPS 线性上涨</b>，
 * 最终在数据库侧以「Too many connections」出现 —— 那时排查方向会先怀疑业务代码漏关连接。
 * 部署方有池（HikariCP / 自研）时应当换成池。
 *
 * <p><b>口令不进日志</b>：{@link #toString()} 把口令打成 {@code ***}。配置对象经常被顺手打进日志，
 * 而这个类持有的是明文口令 —— 与 {@code PublishProcessConfig.Database} 同一处理。
 *
 * <p><b>并发</b>：无状态（三个不可变字段），可跨线程共享。{@code logWriter} 与 {@code loginTimeout}
 * 直接转发给 {@link DriverManager}，而它是 <b>JVM 全局</b>的：设了就影响本 JVM 里所有
 * 走 {@code DriverManager} 的连接。这一点由 {@link DataSource} 接口本身决定（这两个方法没有
 * 「实例级」语义），不是本类的取舍。
 *
 * <p><b>驱动类不在这里加载</b>：由调用方 {@code Class.forName(driver)}（失败信息里能指名是哪个类名）
 * 或由 JDBC 4 的 {@code ServiceLoader} 自动注册。本类只负责「把 url / 账号 / 口令交给 DriverManager」。
 */
public final class DriverManagerDataSource implements DataSource {

    private final String url;

    private final String user;

    private final String password;

    private final String catalog;

    /**
     * @param url      JDBC URL（含库名与参数）
     * @param user     数据库账号
     * @param password 数据库口令（明文；只用于建连接，不进 {@link #toString()}）
     */
    public DriverManagerDataSource(String url, String user, String password) {
        this(url, user, password, null);
    }

    /**
     * 带库名（{@code catalog}）的版本：连接建好后先 {@code setCatalog}。
     *
     * <p><b>为什么需要它</b>：库里登记的连接串常常只有主机与端口（库名在「逻辑库 → 物理库」的
     * 映射表里，例如外部 {@code dbconnector} 的 {@code PhysicalDbDefine.realName}），
     * 而 MySQL 在 URL 不带库名时执行 {@code SELECT ... FROM CommonConfig} 会回
     * {@code errorCode=1046 No database selected}（2026-11-13 在本仓库实测，见
     * {@code platform-results/2026-11-13_zone-startup-summary/}）。外部的 {@code ConnPoolDb#getConnection(int)}
     * 也是这么做的（{@code javap} 实测：{@code ConnPool.setCatalog(realName)}），这里对齐同一语义。
     *
     * @param catalog 要切到的库名；{@code null} 表示不改，由 {@code url} 决定（与旧行为一致）
     */
    public DriverManagerDataSource(String url, String user, String password, String catalog) {
        this.url = Objects.requireNonNull(url, "url");
        this.user = Objects.requireNonNull(user, "user");
        this.password = Objects.requireNonNull(password, "password");
        this.catalog = catalog;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return applyCatalog(DriverManager.getConnection(url, user, password));
    }

    /**
     * 用调用方给的账号建连接（忽略本实例的账号）。
     *
     * <p>实现成「真的换账号」而不是「忽略参数返回默认连接」：后者在排查「为什么换账号没生效」时
     * 会把方向引到权限上，而实际是本方法没做事。
     */
    @Override
    public Connection getConnection(String username, String passwd) throws SQLException {
        return applyCatalog(DriverManager.getConnection(url, username, passwd));
    }

    /**
     * 切库；切不到就<b>关掉连接并抛</b>。
     *
     * <p>为什么不吞掉异常继续返回连接：那条连接要么连在 {@code url} 指定的库上、要么根本没库，
     * 于是后续查询读到的是<b>另一个库的数据</b>或直接 1046 —— 两种都比「建连接失败」难查得多，
     * 而且错误位置离真正原因（库名配错）很远。
     */
    private Connection applyCatalog(Connection connection) throws SQLException {
        if (catalog == null) {
            return connection;
        }
        try {
            connection.setCatalog(catalog);
            return connection;
        } catch (SQLException e) {
            try {
                connection.close();
            } catch (SQLException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    @Override
    public PrintWriter getLogWriter() {
        return DriverManager.getLogWriter();
    }

    @Override
    public void setLogWriter(PrintWriter out) {
        DriverManager.setLogWriter(out);
    }

    @Override
    public void setLoginTimeout(int seconds) {
        DriverManager.setLoginTimeout(seconds);
    }

    @Override
    public int getLoginTimeout() {
        return DriverManager.getLoginTimeout();
    }

    /**
     * 没有「父 logger」可返回：{@link DriverManager} 是静态门面，不像具体驱动那样有 logger 层级，
     * 所以给全局 logger（与仓库里其它最简 {@code DataSource} 实现一致）。
     */
    @Override
    public Logger getParentLogger() {
        return Logger.getGlobal();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("不是 " + iface.getName() + " 的包装：" + getClass().getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }

    /** 口令打成 {@code ***}：本对象常被顺手打进日志或异常消息。 */
    @Override
    public String toString() {
        return "DriverManagerDataSource[url=" + url + ", user=" + user
                + (catalog == null ? "" : ", catalog=" + catalog) + ", password=***]";
    }
}
