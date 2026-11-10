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

    /**
     * @param url      JDBC URL（含库名与参数）
     * @param user     数据库账号
     * @param password 数据库口令（明文；只用于建连接，不进 {@link #toString()}）
     */
    public DriverManagerDataSource(String url, String user, String password) {
        this.url = Objects.requireNonNull(url, "url");
        this.user = Objects.requireNonNull(user, "user");
        this.password = Objects.requireNonNull(password, "password");
    }

    @Override
    public Connection getConnection() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    /**
     * 用调用方给的账号建连接（忽略本实例的账号）。
     *
     * <p>实现成「真的换账号」而不是「忽略参数返回默认连接」：后者在排查「为什么换账号没生效」时
     * 会把方向引到权限上，而实际是本方法没做事。
     */
    @Override
    public Connection getConnection(String username, String passwd) throws SQLException {
        return DriverManager.getConnection(url, username, passwd);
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
        return "DriverManagerDataSource[url=" + url + ", user=" + user + ", password=***]";
    }
}
