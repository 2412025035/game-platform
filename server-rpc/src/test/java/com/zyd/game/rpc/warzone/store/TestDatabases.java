package com.zyd.game.rpc.warzone.store;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;

import javax.sql.DataSource;

import org.junit.Assume;

/**
 * 真实库用例的共用前置：读 {@code -Dplatform.db.properties}、装驱动、造 {@link DataSource}。
 *
 * <p><b>为什么缺省跳过而不是失败</b>：本模块 pom 里没有 JDBC 驱动（MySQL Connector/J 是 GPL-2.0，
 * 与本工程许可不兼容），驱动由部署方提供。若这些用例缺省就红，任何没装库的机器上
 * {@code mvn -o install} 都会失败 —— 那不是代码问题。
 *
 * <p><b>为什么 {@code Assume} 写在 helper 里也有效</b>：{@code Assume} 抛的是
 * {@code AssumptionViolatedException}，从 {@code @BeforeClass} 调用时会让整个类被标记为 skipped，
 * 与写在测试类里等价。
 *
 * <p>属性键（都在仓库之外的文件里，见 {@code platform/docs/database-schema.md} §5）：
 * {@code url} / {@code user} / {@code password} / {@code driver}，指向 {@code platform_warzone}；
 * 需要区服目录的用例会把 {@code url} 的库名换成 {@code platform_test_zone}（见 {@link #fixtureSchema()}）。
 *
 * <p><b>为什么是 public</b>：同一份前置现在有两个包要用 —— {@code ...warzone.store} 的真实数据源用例
 * 与 {@code ...warzone.publish} 的发布进程用例（它要起真进程、连真库）。复制一份会让
 * 「测试库名」「驱动怎么装」在两处各自漂移，而漂移的表现是「一边全绿、另一边静默跳过」。
 */
public final class TestDatabases {

    private static final String PROPERTY = "platform.db.properties";

    /** 测试库名，与 {@code platform/db/95-test-fixture-zone-directory.sql} 保持一致。 */
    public static final String FIXTURE_DATABASE = "platform_test_zone";

    /** 建表脚本文件名，与 {@code platform/db/95-test-fixture-zone-directory.sql} 保持一致。 */
    private static final String FIXTURE_SCRIPT = "95-test-fixture-zone-directory.sql";

    private static Properties properties;

    private TestDatabases() {
    }

    public static synchronized Properties properties() {
        if (properties != null) {
            return properties;
        }
        String path = System.getProperty(PROPERTY);
        Assume.assumeTrue("未提供 -D" + PROPERTY + "，跳过真实库用例", path != null && !path.isBlank());
        Assume.assumeTrue("properties 文件不存在：" + path, Files.isRegularFile(Path.of(path)));
        Properties loaded = new Properties();
        try (InputStream in = Files.newInputStream(Path.of(path))) {
            loaded.load(in);
        } catch (IOException e) {
            Assume.assumeNoException("读不了 properties：" + path, e);
        }
        try {
            Class.forName(loaded.getProperty("driver", "com.mysql.cj.jdbc.Driver"));
        } catch (ClassNotFoundException e) {
            Assume.assumeNoException("JDBC 驱动不在 classpath（本模块不声明驱动依赖）", e);
        }
        properties = loaded;
        return properties;
    }

    /** 指向 {@code platform_warzone}（发布记录 + 规则）。 */
    public static DataSource platform() {
        return dataSource("url", "platform_warzone");
    }

    /** 指向测试库 {@code platform_test_zone}：URL 由 {@code url} 换库名得到，不会碰到真实资源库。 */
    public static DataSource fixtureSchema() {
        Properties props = properties();
        return new SimpleDataSource(withDatabase(props.getProperty("url"), FIXTURE_DATABASE),
                props.getProperty("user"), props.getProperty("password"));
    }

    /** 建测试样例结构（执行 {@code platform/db/95-test-fixture-zone-directory.sql}），幂等。 */
    public static void ensureFixtureSchema() throws SQLException {
        Path script = fixtureScript();
        String sql;
        try {
            sql = Files.readString(script, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了夹具脚本：" + script, e);
        }
        try (Connection connection = platform().getConnection();
             java.sql.Statement statement = connection.createStatement()) {
            for (String raw : sql.split(";")) {
                String trimmed = stripComments(raw);
                if (!trimmed.isEmpty()) {
                    statement.execute(trimmed);
                }
            }
        }
    }

    private static Path fixtureScript() {
        String explicit = System.getProperty("platform.db.fixture.sql");
        if (explicit != null && !explicit.isBlank()) {
            Path given = Path.of(explicit).toAbsolutePath().normalize();
            if (Files.isRegularFile(given)) {
                return given;
            }
            throw new IllegalStateException("-Dplatform.db.fixture.sql 指向的文件不存在：" + given);
        }
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        // 用例既可能从 platform/ 跑（IDE、手工 java），也可能从 platform/server-rpc/ 跑（Maven 模块目录），
        // 两种都要能找到 —— 只认一种的结果是另一种下整类被静默跳过，而那看起来像「全绿」。
        List<Path> candidates = List.of(
                cwd.resolve("db").resolve(FIXTURE_SCRIPT),
                cwd.resolve("..").resolve("db").resolve(FIXTURE_SCRIPT),
                cwd.resolve("server-rpc").resolve("..").resolve("db").resolve(FIXTURE_SCRIPT));
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.normalize())) {
                return candidate.normalize();
            }
        }
        throw new IllegalStateException("找不到夹具脚本 " + FIXTURE_SCRIPT + "（试过 " + candidates
                + "）；用 -Dplatform.db.fixture.sql=<绝对路径> 显式指定。"
                + "这里刻意不用 Assume：静默跳过会让「区服目录 5 条」看起来从没跑过却全绿。");
    }

    private static String stripComments(String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        for (String line : raw.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("--")) {
                continue;
            }
            sb.append(line).append('\n');
        }
        return sb.toString().trim();
    }

    /**
     * 把 JDBC URL 的库名换掉，保留主机/端口/参数。
     * <p>用字符串手术而不是「再拼一个 URL」，是因为主机与参数（{@code useSSL} / {@code serverTimezone}）
     * 已经在 properties 里定好了，重拼会漏参数并让报错变成「时区错」这种与用例无关的形态。
     */
    public static String withDatabase(String url, String database) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("properties 里没有 url，无法推导夹具库地址");
        }
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        String suffix = query < 0 ? "" : url.substring(query);
        int slash = base.lastIndexOf('/');
        if (slash < 0) {
            throw new IllegalArgumentException("URL 里找不到库名：" + url);
        }
        return base.substring(0, slash + 1) + database + suffix;
    }

    private static DataSource dataSource(String urlKey, String hint) {
        Properties props = properties();
        String url = props.getProperty(urlKey);
        Assume.assumeTrue("properties 里没有 " + urlKey + "，跳过需要" + hint + "的用例",
                url != null && !url.isBlank());
        return new SimpleDataSource(url, props.getProperty("user"), props.getProperty("password"));
    }

    /** 最简 DataSource：每次 {@code getConnection} 都新建（用例量小，不需要池）。 */
    private static final class SimpleDataSource implements DataSource {

        private final String url;

        private final String user;

        private final String password;

        private SimpleDataSource(String url, String user, String password) {
            this.url = url;
            this.user = user;
            this.password = password;
        }

        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, user, password);
        }

        @Override
        public Connection getConnection(String username, String passwd) throws SQLException {
            return DriverManager.getConnection(url, username, passwd);
        }

        @Override
        public java.io.PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(java.io.PrintWriter out) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setLoginTimeout(int seconds) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int getLoginTimeout() {
            return 0;
        }

        @Override
        public java.util.logging.Logger getParentLogger() {
            return java.util.logging.Logger.getGlobal();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("不是包装类");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
