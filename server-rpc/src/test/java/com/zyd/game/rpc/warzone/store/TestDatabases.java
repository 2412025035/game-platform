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
 * 真实库用例的共用前置：读 {@code -Dwarzone.db.properties}（回退到 {@code -Dplatform.db.properties}）、
 * 装驱动、造 {@link DataSource}。
 *
 * <p><b>为什么缺省跳过而不是失败</b>：本模块 pom 里没有 JDBC 驱动（MySQL Connector/J 是 GPL-2.0，
 * 与本工程许可不兼容），驱动由部署方提供。若这些用例缺省就红，任何没装库的机器上
 * {@code mvn -o install} 都会失败 —— 那不是代码问题。
 *
 * <p><b>为什么 {@code Assume} 写在 helper 里也有效</b>：{@code Assume} 抛的是
 * {@code AssumptionViolatedException}，从 {@code @BeforeClass} 调用时会让整个类被标记为 skipped，
 * 与写在测试类里等价。
 *
 * <p><b>为什么有专用的 {@code warzone.db.properties}（2026-11-30 修）</b>：本模块与
 * {@code mainserver} / {@code misc} 曾共用一个 {@code platform.db.properties}，但两者指向
 * <b>不同的库</b>（这里要 {@code platform_warzone}，那里要 {@code platform_config}）。
 * 后果实测：把该属性指向 config 库后，本模块 23 条真库用例报
 * {@code Table 'platform_config.warzone_rule' doesn't exist} —— 看起来像建表脚本坏了，
 * 实际只是属性指向错了；而把指向改成 warzone 库，`mainserver` 的真库用例又会反过来红。
 * 也就是说<b>「一条命令跑全量带真库测试」根本做不到</b>。
 * 现在：优先读 {@code warzone.db.properties}，没设则回退到 {@code platform.db.properties}
 * （保留老用法，不让已有脚本失效）。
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

    /** 专用属性：指向 {@code platform_warzone}。 */
    public static final String PROPERTY_WARZONE = "warzone.db.properties";

    /** 兼容属性：旧脚本仍传这一个，但它的 url 必须指向 warzone 库。 */
    public static final String PROPERTY_LEGACY = "platform.db.properties";

    /** 测试库名，与 {@code platform/db/test-fixtures/95-test-fixture-zone-directory.sql} 保持一致。 */
    public static final String FIXTURE_DATABASE = "platform_test_zone";

    /** 建表脚本文件名，与 {@code platform/db/test-fixtures/95-test-fixture-zone-directory.sql} 保持一致。 */
    private static final String FIXTURE_SCRIPT = "95-test-fixture-zone-directory.sql";

    private static Properties properties;

    private TestDatabases() {
    }

    public static synchronized Properties properties() {
        if (properties != null) {
            return properties;
        }
        String propertyName = resolvePropertyName();
        String path = System.getProperty(propertyName);
        Assume.assumeTrue("未提供 -D" + PROPERTY_WARZONE + "（或回退的 -D" + PROPERTY_LEGACY
                + "），跳过真实库用例", path != null && !path.isBlank());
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

    /**
     * 选哪个属性名：{@code warzone.db.properties} 优先，未设时回退到 {@code platform.db.properties}。
     *
     * <p>回退不是"兼容过去"的临时代码，而是<b>避免静默跳过</b>：老脚本只传后者时若不回退，
     * 这些用例会全部被 {@code Assume} 跳过、报告看起来"通过"，而实际上一条真库断言都没跑。
     */
    private static String resolvePropertyName() {
        String dedicated = System.getProperty(PROPERTY_WARZONE);
        return dedicated != null && !dedicated.isBlank() ? PROPERTY_WARZONE : PROPERTY_LEGACY;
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

    /** 建测试样例结构（执行 {@code platform/db/test-fixtures/95-test-fixture-zone-directory.sql}），幂等。 */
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
                cwd.resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT),
                cwd.resolve("..").resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT),
                cwd.resolve("server-rpc").resolve("..").resolve("db").resolve("test-fixtures").resolve(FIXTURE_SCRIPT));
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
