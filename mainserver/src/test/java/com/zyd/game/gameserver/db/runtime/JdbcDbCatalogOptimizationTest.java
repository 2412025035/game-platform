package com.zyd.game.gameserver.db.runtime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.PrintWriter;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;

import javax.sql.DataSource;

import org.junit.Test;

/**
 * {@link JdbcDb} 对云数据库代理的 {@code setCatalog} 优化（纯逻辑：动态代理录制调用次数，不连库）。
 *
 * <h2>为什么值得单独测</h2>
 * 云代理（RDS / PolarDB / Aurora Proxy）上每次 {@code setCatalog} 可能多一次往返、甚至把会话
 * 钉在某个后端节点；个别代理直接禁止跨库切换。池里的连接常常已经停在目标库，这时再下发一次纯属浪费。
 * 而「少下发」与「该下发却漏了」在功能测试里看不出区别 —— 后者表现是<b>查询打到别的库</b>，
 * 日志全绿。所以这里逐条钉死调用次数。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@link JdbcDb} 的 {@code borrow()} 改回无条件 {@code setCatalog} →
 * {@link #skipsSetCatalogWhenConnectionIsAlreadyOnTheTargetDatabase()} 红（实测 {@code expected:<0> but was:<1>}）。
 */
public class JdbcDbCatalogOptimizationTest {

    @Test
    public void skipsSetCatalogWhenConnectionIsAlreadyOnTheTargetDatabase() {
        RecordingConnection connection = new RecordingConnection("user_z7", null);

        new JdbcDb("user_z7", "user_z7", new FixedDataSource(connection)).executeCommand("SELECT 1");

        assertEquals("已经在目标库上：一次 setCatalog 都不该发", 0, connection.setCatalogCount.get());
    }

    @Test
    public void setsCatalogWhenConnectionIsOnAnotherDatabase() {
        RecordingConnection connection = new RecordingConnection("user_z8", null);

        new JdbcDb("user_z7", "user_z7", new FixedDataSource(connection)).executeCommand("SELECT 1");

        assertEquals("当前在别的库：必须下发一次", 1, connection.setCatalogCount.get());
        assertEquals("user_z7", connection.lastCatalog);
    }

    @Test
    public void nullCatalogNeverTouchesTheConnection() {
        RecordingConnection connection = new RecordingConnection("anything", null);

        new JdbcDb("user_z7", null, new FixedDataSource(connection)).executeCommand("SELECT 1");

        assertEquals("catalog 为 null（URL 已带库名）→ 不下发", 0, connection.setCatalogCount.get());
    }

    @Test
    public void getCatalogFailureFallsBackToSetCatalog() {
        RecordingConnection connection = new RecordingConnection(null, new SQLException("代理不支持读 catalog"));

        new JdbcDb("user_z7", "user_z7", new FixedDataSource(connection)).executeCommand("SELECT 1");

        assertEquals("读不到 catalog 不等于已经在目标库：照旧下发一次", 1, connection.setCatalogCount.get());
    }

    @Test
    public void setCatalogFailureIsLoud() {
        RecordingConnection connection = new RecordingConnection("other", null);
        connection.failSetCatalog = new SQLException("代理禁止跨库切换");

        try {
            new JdbcDb("user_z7", "user_z7", new FixedDataSource(connection)).executeCommand("SELECT 1");
            throw new AssertionError("setCatalog 失败必须抛，不能继续在错的库上执行");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带库名：" + expected.getMessage(), expected.getMessage().contains("user_z7"));
        }
        assertTrue("失败后连接必须归还（关闭），不能带着未知 catalog 留在池里", connection.closed);
    }

    // ========== JdbcUrlCatalog ==========

    @Test
    public void urlWithDatabaseIsDetected() {
        assertEquals(Optional.of("user_z7"),
                JdbcUrlCatalog.databaseOf("jdbc:mysql://rds001:3306/user_z7"));
        assertEquals(Optional.of("user_z7"),
                JdbcUrlCatalog.databaseOf("jdbc:mysql://rds001:3306/user_z7?useSSL=false&serverTimezone=UTC"));
        assertEquals(Optional.of("user_z7"),
                JdbcUrlCatalog.databaseOf("jdbc:mariadb://rds001:3306/user_z7;allowMultiQueries=true"));
        assertTrue(JdbcUrlCatalog.hasExplicitDatabase("jdbc:mysql://rds001:3306/user_z7"));
    }

    @Test
    public void multiHostUrlKeepsTheDatabaseSegment() {
        assertEquals(Optional.of("user_z7"), JdbcUrlCatalog.databaseOf(
                "jdbc:mysql://host1:3306,host2:3306/user_z7?useSSL=false"));
    }

    @Test
    public void urlWithoutDatabaseIsNotDetected() {
        assertFalse(JdbcUrlCatalog.hasExplicitDatabase("jdbc:mysql://rds001:3306/?useSSL=false"));
        assertFalse(JdbcUrlCatalog.hasExplicitDatabase("jdbc:mysql://rds001:3306"));
        assertFalse(JdbcUrlCatalog.hasExplicitDatabase("jdbc:mysql://rds001:3306/"));
        assertFalse(JdbcUrlCatalog.hasExplicitDatabase(null));
        assertFalse(JdbcUrlCatalog.hasExplicitDatabase("   "));
    }

    @Test
    public void nonAuthorityUrlsAreNotGuessed() {
        // jdbc:h2:mem:test / jdbc:oracle:thin:@... 没有 // 段；猜错会让本该下发的 setCatalog 被跳过
        assertFalse(JdbcUrlCatalog.hasExplicitDatabase("jdbc:h2:mem:test;DB_CLOSE_DELAY=-1"));
        assertFalse(JdbcUrlCatalog.hasExplicitDatabase("jdbc:oracle:thin:@host:1521:sid"));
    }

    // ========== 夹具 ==========

    /** 录制 {@code setCatalog} 的假连接；其余方法返回默认值，不发任何真实 SQL。 */
    private static final class RecordingConnection implements InvocationHandler {

        private final String currentCatalog;
        private final SQLException getCatalogFailure;
        private final AtomicInteger setCatalogCount = new AtomicInteger();
        private volatile String lastCatalog;
        private volatile SQLException failSetCatalog;
        private volatile boolean closed;

        private RecordingConnection(String currentCatalog, SQLException getCatalogFailure) {
            this.currentCatalog = currentCatalog;
            this.getCatalogFailure = getCatalogFailure;
        }

        private Connection proxy() {
            return (Connection) Proxy.newProxyInstance(RecordingConnection.class.getClassLoader(),
                    new Class<?>[]{Connection.class}, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "getCatalog":
                    if (getCatalogFailure != null) {
                        throw getCatalogFailure;
                    }
                    return currentCatalog;
                case "setCatalog":
                    setCatalogCount.incrementAndGet();
                    lastCatalog = (String) args[0];
                    if (failSetCatalog != null) {
                        throw failSetCatalog;
                    }
                    return null;
                case "prepareStatement":
                    return newStatementProxy();
                case "close":
                    closed = true;
                    return null;
                case "isClosed":
                    return closed;
                case "toString":
                    return "RecordingConnection";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return defaultValue(method.getReturnType());
            }
        }

        private PreparedStatement newStatementProxy() {
            return (PreparedStatement) Proxy.newProxyInstance(RecordingConnection.class.getClassLoader(),
                    new Class<?>[]{PreparedStatement.class}, (statementProxy, method, args) -> {
                        switch (method.getName()) {
                            case "executeUpdate":
                                return 1;
                            case "execute":
                                return false;
                            case "executeQuery":
                                return null;
                            case "close":
                            case "setObject":
                            case "addBatch":
                            case "clearParameters":
                                return null;
                            case "toString":
                                return "RecordingStatement";
                            case "hashCode":
                                return System.identityHashCode(statementProxy);
                            case "equals":
                                return statementProxy == args[0];
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }

        private static Object defaultValue(Class<?> type) {
            if (!type.isPrimitive()) {
                return null;
            }
            if (type == boolean.class) {
                return false;
            }
            if (type == void.class) {
                return null;
            }
            if (type == long.class) {
                return 0L;
            }
            if (type == double.class) {
                return 0d;
            }
            if (type == float.class) {
                return 0f;
            }
            if (type == char.class) {
                return (char) 0;
            }
            if (type == byte.class) {
                return (byte) 0;
            }
            if (type == short.class) {
                return (short) 0;
            }
            return 0;
        }
    }

    /** 只返回同一个假连接的数据源。 */
    private static final class FixedDataSource implements DataSource {

        private final Connection connection;

        private FixedDataSource(RecordingConnection recording) {
            this.connection = recording.proxy();
        }

        @Override
        public Connection getConnection() {
            return connection;
        }

        @Override
        public Connection getConnection(String username, String password) {
            return connection;
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {
        }

        @Override
        public void setLoginTimeout(int seconds) {
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException("用例不连库");
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("用例不连库");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
