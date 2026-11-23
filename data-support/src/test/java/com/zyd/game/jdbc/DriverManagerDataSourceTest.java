package com.zyd.game.jdbc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.PrintWriter;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.util.Properties;
import java.util.logging.Logger;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * {@link DriverManagerDataSource} 的<b>连接参数传递契约</b>（不需要数据库：向 {@link DriverManager}
 * 注册一个只认本用例 URL 前缀的假驱动）。
 *
 * <p><b>为什么这几条值得测</b>：这个类的作用就是把「url / 账号 / 口令」原样交给驱动。写错时不会报错 ——
 * 只会连到另一个库、或用另一个账号连（于是看到的是权限问题），而现象离「参数没传对」很远。
 * 另外 {@code toString} 里漏出口令是安全问题，且它只在「有人顺手把配置打进日志」时才暴露。
 */
public class DriverManagerDataSourceTest {

    private FakeDriver driver;

    private String url;

    @Before
    public void registerFakeDriver() throws SQLException {
        url = "jdbc:fake-ds-test:" + System.nanoTime();
        driver = new FakeDriver();
        DriverManager.registerDriver(driver);
    }

    @After
    public void deregisterFakeDriver() throws SQLException {
        DriverManager.deregisterDriver(driver);
    }

    @Test
    public void getConnectionShouldPassConfiguredUrlAndCredentials() throws SQLException {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "app", "s3cret");

        try (Connection connection = dataSource.getConnection()) {
            assertTrue("应当拿到驱动给的连接", connection != null);
        }

        assertEquals("URL 必须原样交给驱动（换库只能靠改它）", url, driver.lastUrl);
        assertEquals("app", driver.lastInfo.getProperty("user"));
        assertEquals("s3cret", driver.lastInfo.getProperty("password"));
    }

    @Test
    public void getConnectionWithExplicitCredentialsShouldReallyOverride() throws SQLException {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "app", "s3cret");

        try (Connection connection = dataSource.getConnection("ops", "other")) {
            assertTrue(connection != null);
        }

        assertEquals("显式账号必须真的替换掉配置里的账号", "ops", driver.lastInfo.getProperty("user"));
        assertEquals("other", driver.lastInfo.getProperty("password"));
    }

    @Test
    public void withoutCatalogTheConnectionIsUsedAsIs() throws SQLException {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "app", "s3cret");

        try (Connection connection = dataSource.getConnection()) {
            assertTrue(connection != null);
        }

        assertNull("没给库名时不该动连接的 catalog（旧行为不变）", driver.lastCatalog);
        assertEquals("没切库就谈不上失败，连接必须正常关掉", 1, driver.closeCount);
    }

    @Test
    public void catalogIsAppliedToEveryConnection() throws SQLException {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "app", "s3cret", "pjc5n_resource");

        dataSource.getConnection().close();
        dataSource.getConnection().close();

        assertEquals("库名必须每条连接都设（本类不池化，设一次不够）", "pjc5n_resource", driver.lastCatalog);
        assertEquals("两次 getConnection 都要切库", 2, driver.catalogCount);
    }

    @Test
    public void explicitCredentialsAlsoGetTheCatalog() throws SQLException {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "app", "s3cret", "pjc5n_resource");

        try (Connection connection = dataSource.getConnection("ops", "other")) {
            assertTrue(connection != null);
        }

        assertEquals("换账号那条路径也要切库，否则读的是 url 里的库", "pjc5n_resource", driver.lastCatalog);
    }

    /**
     * 切库失败必须<b>关连接并抛</b>。
     *
     * <p>为什么这条比「抛不抛」更重要：如果吞掉异常把连接交出去，后续 SQL 会跑在 url 指定的库上
     * （或根本没库），得到的是「另一个库的数据」或 1046 —— 两种都比建连接失败难查得多，
     * 而错误位置离真正原因（库名配错）很远。连接不关则是泄漏。
     */
    @Test
    public void catalogFailureClosesTheConnectionAndThrows() throws SQLException {
        driver.catalogFailure = new SQLException("Unknown database 'nope'");
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "app", "s3cret", "nope");

        try {
            dataSource.getConnection();
            fail("切不到库必须抛，不能把连错库的连接交出去");
        } catch (SQLException expected) {
            assertTrue("原始原因要保留，实际：" + expected.getMessage(),
                    expected.getMessage().contains("Unknown database 'nope'"));
        }
        assertEquals("失败时连接必须被关掉，否则每次刷新泄漏一条", 1, driver.closeCount);
    }

    @Test
    public void toStringMentionsTheCatalog() {
        String withCatalog = new DriverManagerDataSource(url, "app", "s3cret", "pjc5n_resource").toString();
        String withoutCatalog = new DriverManagerDataSource(url, "app", "s3cret").toString();

        assertTrue("连错库时库名是唯一线索，必须打出来", withCatalog.contains("catalog=pjc5n_resource"));
        assertTrue("没配库名时不该打一个空字段", !withoutCatalog.contains("catalog="));
    }

    @Test
    public void unwrapShouldReturnItselfAndRejectOtherTypes() throws SQLException {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(url, "app", "s3cret");

        assertSame(dataSource, dataSource.unwrap(DriverManagerDataSource.class));
        assertTrue(dataSource.isWrapperFor(DriverManagerDataSource.class));
        try {
            dataSource.unwrap(PrintWriter.class);
            fail("不是自己的类型必须抛 SQLException，不能返回 null");
        } catch (SQLException expected) {
            assertTrue(expected.getMessage().contains(DriverManagerDataSource.class.getName()));
        }
    }

    @Test
    public void toStringShouldMaskThePassword() {
        String text = new DriverManagerDataSource(url, "app", "s3cret").toString();

        assertTrue("URL 要留着（排查连错库要靠它）", text.contains(url));
        assertTrue("口令必须打码", text.contains("password=***"));
        assertTrue("口令不能出现在任何位置，实际：" + text, !text.contains("s3cret"));
    }

    /** 只认 {@code jdbc:fake-ds-test:} 的假驱动：记录 DriverManager 交给它的参数。 */
    private static final class FakeDriver implements Driver {

        private String lastUrl;

        private Properties lastInfo;

        private String lastCatalog;

        private int catalogCount;

        private int closeCount;

        private SQLException catalogFailure;

        @Override
        public Connection connect(String candidateUrl, Properties info) {
            if (!acceptsURL(candidateUrl)) {
                return null;
            }
            lastUrl = candidateUrl;
            lastInfo = info;
            return (Connection) Proxy.newProxyInstance(FakeDriver.class.getClassLoader(),
                    new Class<?>[] {Connection.class}, (proxy, method, args) -> {
                        if (method.getName().equals("close")) {
                            closeCount++;
                            return null;
                        }
                        if (method.getName().equals("setCatalog")) {
                            if (catalogFailure != null) {
                                throw catalogFailure;
                            }
                            lastCatalog = (String) args[0];
                            catalogCount++;
                            return null;
                        }
                        if (method.getName().equals("toString")) {
                            return "fake-connection";
                        }
                        throw new UnsupportedOperationException(method.getName());
                    });
        }

        @Override
        public boolean acceptsURL(String candidateUrl) {
            return candidateUrl != null && candidateUrl.startsWith("jdbc:fake-ds-test:");
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String candidateUrl, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getGlobal();
        }
    }
}
