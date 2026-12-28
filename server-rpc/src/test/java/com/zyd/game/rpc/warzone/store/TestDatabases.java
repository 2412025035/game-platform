package com.zyd.game.rpc.warzone.store;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Properties;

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
 * 现在：优先读 {@code warzone.db.properties}，没设则回退到 {@code platform.db.properties}。
 *
 * <p><b>2026-12-10 起：一个 properties 文件就够</b>（原来要两三个 {@code -D}）。三件事一起改：
 * <ul>
 *   <li>回退到 {@code platform.db.properties} 时，{@link #platform()} 会把 URL 的库名换成
 *       {@code platform_warzone}（{@link #withDatabase}）—— properties 里的库名对这里不再有意义，
 *       它只负责「服务器 + 账号」；于是同一个文件既能喂 {@code mainserver} / {@code misc}
 *       （它们自己会把库名换成 {@code platform_test_*}），也能喂本模块；</li>
 *   <li>表结构<b>自动补齐</b>：{@link #ensureWarzoneSchema} 发现战区表不存在就执行
 *       {@code db/schema/10-platform_warzone.schema.sql}（幂等 DDL），不再要求「先手工导一遍 schema」——
 *       实测踩过：库已经建过但缺新加的 {@code cross_*} 表时，报的是
 *       「Table 'cross_shard_lease' doesn't exist」，看起来像代码问题；</li>
 *   <li>库名<b>防呆</b>：表不存在且目标库名既不含 {@code warzone} 也不含 {@code test} 时直接抛错并指名 URL，
 *       而不是默默去别人库里建表。</li>
 * </ul>
 * 显式给了 {@code -Dwarzone.db.properties} 时仍<b>原样使用</b>它的 URL（老脚本不会变行为）。
 *
 * <p>属性键（都在仓库之外的文件里，见 {@code docs/reference/database-schema.md} §5）：
 * {@code url} / {@code user} / {@code password} / {@code driver}；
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

    /**
     * 「读现成的配置文件」：指一个已经在仓库 / 部署目录里的 YAML（例如
     * {@code gm/src/main/resources/application.yml} 或部署目录的 {@code conf/application.yml}），
     * 从里面取 {@code gm.audit.jdbc.*} / {@code gm.params.jdbc.*} / {@code gm.config-tables.jdbc.*}
     * 的 {@code url / username / password}，再把库名换成 {@code platform_warzone}。
     *
     * <p><b>为什么需要这一条</b>：仓库里本来就有现成的库连接配置（`gm` 的 application.yml，
     * 默认值直接指向本机开发库），可它写的是 {@code platform_gm}。测试要的是
     * {@code platform_warzone}，但<b>服务器地址与账号是同一套</b> —— 换库名就够，不必再维护一份
     * properties。给了 {@link #PROPERTY_WARZONE} 时以它为准（精确指定另一个库/账号）。
     */
    public static final String PROPERTY_CONFIG = "platform.db.config";

    /** 从配置文件里取连接的键前缀，按顺序找第一个 url 非空的。 */
    private static final List<String> CONFIG_JDBC_PREFIXES = List.of("gm.audit.jdbc", "gm.params.jdbc",
            "gm.config-tables.jdbc", "gm.mail.jdbc");

    /** 测试库名，与 {@code game-platform/db/test-fixtures/95-platform_test_zone.fixture.sql} 保持一致。 */
    public static final String FIXTURE_DATABASE = "platform_test_zone";

    /** 隔离测试库名：回退路径下 {@link #platform()} 会把 URL 的库名换成它（不碰业务库 platform_warzone）。 */
    public static final String WARZONE_DATABASE = "platform_test_warzone";

    /** 建表脚本文件名，与 {@code game-platform/db/test-fixtures/95-platform_test_zone.fixture.sql} 保持一致。 */
    private static final String FIXTURE_SCRIPT = "95-platform_test_zone.fixture.sql";

    /** 战区建表脚本：{@code db/schema/} 下的幂等 DDL。 */
    private static final String WARZONE_SCHEMA_SCRIPT = "10-platform_warzone.schema.sql";

    /** 判定「这个库已经是战区库」的表：缺任意一张就补建（真库是逐步加表的，见类注释）。 */
    private static final List<String> WARZONE_TABLES = List.of("warzone_rule", "warzone_publication",
            "cross_placement_revision", "cross_shard_lease");

    private static final java.util.concurrent.locks.ReentrantLock SCHEMA_LOCK =
            new java.util.concurrent.locks.ReentrantLock();

    private static volatile boolean warzoneSchemaEnsured;

    private static Properties properties;

    private TestDatabases() {
    }

    public static synchronized Properties properties() {
        if (properties != null) {
            return properties;
        }
        String propertyName = resolvePropertyName();
        String path = System.getProperty(propertyName);
        if (path == null || path.isBlank()) {
            throw new IllegalStateException("未提供 -D" + PROPERTY_WARZONE + " / -D" + PROPERTY_LEGACY + " / -D"
                    + PROPERTY_CONFIG + "，真实库用例不再跳过；默认请通过 mvn test 运行");
        }
        if (!Files.isRegularFile(Path.of(path))) {
            throw new IllegalStateException("配置文件不存在：" + path);
        }
        Properties loaded = PROPERTY_CONFIG.equals(propertyName) ? fromConfigFile(Path.of(path)) : fromProperties(
                Path.of(path));
        if (loaded.getProperty("url") == null || loaded.getProperty("url").isBlank()) {
            throw new IllegalStateException("配置文件里没有可用的库连接（" + CONFIG_JDBC_PREFIXES + " 都没有 url）："
                    + path);
        }
        String driver = loaded.getProperty("driver", "");
        if (driver.isBlank()) {
            driver = "org.mariadb.jdbc.Driver";
        }
        try {
            Class.forName(driver);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException("JDBC 驱动不在 classpath（" + driver + "）", e);
        }
        properties = loaded;
        return properties;
    }

    private static Properties fromProperties(Path path) {
        Properties loaded = new Properties();
        try (InputStream in = Files.newInputStream(path)) {
            loaded.load(in);
        } catch (IOException e) {
            throw new IllegalStateException("读不了 properties：" + path, e);
        }
        return loaded;
    }

    /**
     * 从一个现成的 Spring 配置（YAML）里取库连接。
     *
     * <p>支持 {@code ${ENV:默认值}} 占位符（容器里几乎都是这么配的，不解析拿到的是字面量），
     * 按 {@link #CONFIG_JDBC_PREFIXES} 的顺序找第一个 url 非空的块。
     * 一个都找不到时返回空 url —— 由调用方 {@code Assume} 跳过，而不是拿半份配置去连。
     */
    private static Properties fromConfigFile(Path path) {
        Properties result = new Properties();
        Object root;
        String text;
        try {
            text = Files.readString(path, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了配置文件：" + path, e);
        }
        try {
            root = new org.yaml.snakeyaml.Yaml().load(quoteFilterTokens(text));
        } catch (RuntimeException e) {
            throw new IllegalStateException("配置文件不是合法 YAML：" + path + "（" + e.getMessage() + "）", e);
        }
        for (String prefix : CONFIG_JDBC_PREFIXES) {
            Object node = valueAt(root, prefix);
            String url = resolvePlaceholder(textAt(node, "url"));
            if (url == null || url.isBlank()) {
                continue;
            }
            result.setProperty("url", url);
            result.setProperty("user", nullToEmpty(resolvePlaceholder(textAt(node, "username"))));
            result.setProperty("password", nullToEmpty(resolvePlaceholder(textAt(node, "password"))));
            String driver = nullToEmpty(resolvePlaceholder(textAt(node, "driver")));
            // 配置里 driver 留空 = 「按 URL 自动发现」；本仓库分发的驱动是 MariaDB Connector/J
            // （见 server-rpc/pom.xml 的理由）。这里必须落成具体类名：起子进程的用例会把这份
            // properties 抄给子进程，而子进程对「空 driver」的默认值是仓库里没有的 MySQL 驱动，
            // 结果报「JDBC 驱动不在 classpath：com.mysql.cj.jdbc.Driver」。
            result.setProperty("driver", driver.isBlank() ? "org.mariadb.jdbc.Driver" : driver);
            result.setProperty("source", prefix + " @ " + path);
            return result;
        }
        return result;
    }

    /**
     * 把 Maven 资源过滤标记（{@code key: @project.version@}）临时加上引号。
     *
     * <p><b>为什么必须</b>：{@code gm/src/main/resources/application.yml} 里有
     * {@code gm.version: @project.version@}（构建期由 Maven 换成真实版本）。从**源码树**读它时那个
     * {@code @} 还在，YAML 规范不允许标量以 {@code @} 开头，解析直接抛
     * 「found character '@' that cannot start any token」。仓库里那个文件正是最方便的一份
     * （默认值已经指向本机开发库），不处理就只能让使用者另写一份。
     *
     * <p>只改「值恰好是 {@code @xxx@}」的行，别的不碰；已加引号的行不会被再次包裹。
     */
    static String quoteFilterTokens(String text) {
        StringBuilder out = new StringBuilder(text.length() + 64);
        for (String line : text.split("\n", -1)) {
            out.append(line.replaceAll("^(\\s*(?:-\\s+)?[^:#\\s][^:#]*:\\s*)(@[^@\\s]*@)\\s*$", "$1'$2'"))
                    .append('\n');
        }
        return out.toString();
    }

    /** 按 {@code a.b.c} 逐层取值（只处理 Map，够读这几块配置）。 */
    private static Object valueAt(Object root, String path) {
        Object current = root;
        for (String key : path.split("\\.")) {
            if (!(current instanceof java.util.Map<?, ?> map)) {
                return null;
            }
            current = map.get(key);
        }
        return current;
    }

    private static String textAt(Object node, String key) {
        return node instanceof java.util.Map<?, ?> map && map.get(key) instanceof String text ? text : null;
    }

    /**
     * 解析 {@code ${NAME:default}}；没有默认值且环境变量缺失时返回空串。
     *
     * <p>只认环境变量（Spring 也认系统属性，但测试里传系统属性本身就是这条路径要避免的事）。
     */
    static String resolvePlaceholder(String raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.trim();
        if (!text.startsWith("${") || !text.endsWith("}")) {
            return text;
        }
        String body = text.substring(2, text.length() - 1);
        int colon = body.indexOf(':');
        String name = colon < 0 ? body : body.substring(0, colon);
        String fallback = colon < 0 ? "" : body.substring(colon + 1);
        String value = System.getenv(name);
        return value != null && !value.isBlank() ? value : fallback;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * 选哪个属性名：{@code warzone.db.properties} → {@code platform.db.properties} → {@code platform.db.config}。
     *
     * <p>回退不是"兼容过去"的临时代码，而是<b>避免静默跳过</b>：老脚本只传后者时若不回退，
     * 这些用例会全部被 {@code Assume} 跳过、报告看起来"通过"，而实际上一条真库断言都没跑。
     */
    private static String resolvePropertyName() {
        for (String name : List.of(PROPERTY_WARZONE, PROPERTY_LEGACY, PROPERTY_CONFIG)) {
            String value = System.getProperty(name);
            if (value != null && !value.isBlank()) {
                return name;
            }
        }
        return PROPERTY_CONFIG;
    }

    /**
     * 指向 {@code platform_warzone}（发布记录 + 规则 + 承载 + 租约）。
     *
     * <p><b>库名从哪来</b>：显式给了 {@code -Dwarzone.db.properties} 时用它的 URL 原样（老脚本行为不变）；
     * 只有回退到 {@code -Dplatform.db.properties} 时，才把库名换成 {@link #WARZONE_DATABASE} ——
     * 于是同一份 properties 既能喂本模块，也能喂 {@code mainserver} / {@code misc}。
     *
     * <p><b>顺带补表</b>：表不存在就执行 {@code db/schema/10-platform_warzone.schema.sql}（幂等），
     * 见 {@link #ensureWarzoneSchema(DataSource)}。
     */
    public static DataSource platform() {
        Properties props = properties();
        DataSource dataSource = new SimpleDataSource(warzoneUrl(), props.getProperty("user"),
                props.getProperty("password"));
        ensureWarzoneSchema(dataSource);
        return dataSource;
    }

    /**
     * 战区库的有效 URL（{@link #platform()} 与「起真进程」的用例共用同一份判定）。
     *
     * <p>只有显式给了 {@code -Dwarzone.db.properties} 时才原样使用；其余两条路径（
     * {@code platform.db.properties} 与 {@code platform.db.config}）都会把库名换成
     * {@link #WARZONE_DATABASE} —— 前者是为了让一份文件喂所有模块，后者是因为现成的配置写的是
     * {@code platform_gm}。
     *
     * <p>起子进程的用例（{@code WarZonePublishProcessTest}）不能用 properties 里的原始 URL：
     * 那是 {@code platform_config} / {@code platform_gm}，子进程会报
     * 「Table '…warzone_publication' doesn't exist」。
     */
    public static String warzoneUrl() {
        Properties props = properties();
        String raw = props.getProperty("url");
        return PROPERTY_WARZONE.equals(resolvePropertyName()) ? raw : withDatabase(raw, WARZONE_DATABASE);
    }

    /** 指向测试库 {@code platform_test_zone}：URL 由 {@code url} 换库名得到，不会碰到真实资源库。 */
    public static DataSource fixtureSchema() {
        Properties props = properties();
        return new SimpleDataSource(withDatabase(props.getProperty("url"), FIXTURE_DATABASE),
                props.getProperty("user"), props.getProperty("password"));
    }

    /** 建测试样例结构（执行 {@code game-platform/db/test-fixtures/95-platform_test_zone.fixture.sql}），幂等。 */
    public static void ensureFixtureSchema() throws SQLException {
        Path script = fixtureScript();
        String sql;
        try {
            sql = Files.readString(script, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读不了夹具脚本：" + script, e);
        }
        List<String> statements = splitStatements(sql);
        // 两条连接，不能合并成一条：脚本里的建表语句不带 USE，若与 CREATE DATABASE 走同一条连接，
        // 表会建到 properties 指的那个库（platform_warzone）里，夹具库反而缺表 ——
        // 报错落在用例上（Table 'platform_test_zone.zoneconfig' doesn't exist），看起来像被测代码读错库。
        try (Connection connection = platform().getConnection()) {
            executeStatements(connection, statements, true);
        }
        Properties props = properties();
        try (Connection connection = new SimpleDataSource(
                withDatabase(props.getProperty("url"), FIXTURE_DATABASE),
                props.getProperty("user"), props.getProperty("password")).getConnection()) {
            executeStatements(connection, statements, false);
        }
    }

    /** {@code createDatabaseOnly=true} 只跑 {@code CREATE DATABASE}，false 只跑其余语句。 */
    private static void executeStatements(Connection connection, List<String> statements,
                                          boolean createDatabaseOnly) throws SQLException {
        for (String statement : statements) {
            if (isCreateDatabaseStatement(statement) == createDatabaseOnly) {
                try (java.sql.Statement jdbc = connection.createStatement()) {
                    jdbc.execute(statement);
                }
            }
        }
    }

    private static boolean isCreateDatabaseStatement(String sql) {
        return sql.trim().toUpperCase(java.util.Locale.ROOT).startsWith("CREATE DATABASE");
    }

    /**
     * 保证战区库的表结构存在（建库 + 执行 {@code db/schema/10-platform_warzone.schema.sql}）。
     *
     * <p><b>为什么必须自动做</b>：真库是<b>逐步加表</b>的 —— 库早就建过、但新加的 {@code cross_*}
     * 表没补时，用例报「Table 'cross_shard_lease' doesn't exist」，看起来像代码写错了。
     * 2026-12-10 实测就踩到这一条（新写的 15 条承载 / 租约用例全红在缺表上）。
     *
     * <p><b>三步判定</b>：
     * <ol>
     *   <li>四张关键表都在 → 什么都不做（不动已有的库）；</li>
     *   <li>缺表且目标库名不含 {@code warzone} / {@code test} → <b>抛错并指名 URL</b>。
     *       默默去 {@code user_z18} 这类库里建 {@code cross_*} 表是比失败更坏的结果；</li>
     *   <li>否则建库（不存在时）并执行幂等 DDL。</li>
     * </ol>
     *
     * <p><b>并发</b>：{@code ReentrantLock} + {@code volatile} 标记，一个 JVM 只做一次
     * （多个用例类会各自在 {@code @BeforeClass} 里调 {@link #platform()}）。
     */
    public static void ensureWarzoneSchema(DataSource warzone) {
        if (warzoneSchemaEnsured) {
            return;
        }
        SCHEMA_LOCK.lock();
        try {
            if (warzoneSchemaEnsured) {
                return;
            }
            String database = databaseOf(warzone);
            boolean allowedName = database.contains("warzone") || database.contains("test");
            if (schemaExists(database)) {
                if (tablesPresent(warzone, database)) {
                    warzoneSchemaEnsured = true;
                    return;
                }
                if (!allowedName) {
                    throw notAllowed(database);
                }
            } else {
                if (!allowedName) {
                    throw notAllowed(database);
                }
                createDatabase(database);
            }
            String sql;
            try {
                sql = Files.readString(schemaScript(), java.nio.charset.StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new IllegalStateException("读不了建表脚本：" + schemaScript(), e);
            }
            try (Connection connection = warzone.getConnection()) {
                executeScript(connection, sql);
            } catch (SQLException e) {
                throw new IllegalStateException("执行 " + WARZONE_SCHEMA_SCRIPT + " 失败（库=" + database + "）："
                        + e.getMessage() + "；手工执行见 docs/reference/database-schema.md §5", e);
            }
            warzoneSchemaEnsured = true;
        } finally {
            SCHEMA_LOCK.unlock();
        }
    }

    private static IllegalStateException notAllowed(String database) {
        return new IllegalStateException("拒绝在库「" + database + "」上建战区表（缺 " + WARZONE_TABLES + "）："
                + "库名既不含 warzone 也不含 test。请把 properties 的 url 指向 platform_warzone，"
                + "或改用回退路径（不传 -D" + PROPERTY_WARZONE + "）让它自动换成 platform_warzone。");
    }

    private static boolean tablesPresent(DataSource warzone, String database) {
        String sql = "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
        try (Connection connection = warzone.getConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement(sql)) {
            for (String table : WARZONE_TABLES) {
                statement.setString(1, database);
                statement.setString(2, table);
                try (java.sql.ResultSet rs = statement.executeQuery()) {
                    if (!rs.next() || rs.getInt(1) == 0) {
                        return false;
                    }
                }
            }
            return true;
        } catch (SQLException e) {
            throw new IllegalStateException("查不到库 " + database + " 的表清单（连得上吗？）：" + e.getMessage(), e);
        }
    }

    private static Connection serverConnection() throws SQLException {
        Properties props = properties();
        return DriverManager.getConnection(withDatabase(props.getProperty("url"), ""),
                props.getProperty("user"), props.getProperty("password"));
    }

    private static boolean schemaExists(String database) {
        if (database.isBlank()) {
            return false;
        }
        try (Connection connection = serverConnection();
             java.sql.PreparedStatement statement = connection.prepareStatement(
                     "SELECT SCHEMA_NAME FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?")) {
            statement.setString(1, database);
            try (java.sql.ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("连不上服务器（检查 properties 的 url）：" + e.getMessage(), e);
        }
    }

    private static void createDatabase(String database) {
        try (Connection connection = serverConnection();
             java.sql.Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE IF NOT EXISTS `" + database + "` DEFAULT CHARACTER SET utf8mb4");
        } catch (SQLException e) {
            throw new IllegalStateException("建库 " + database + " 失败（账号没有建库权限？）：" + e.getMessage()
                    + "；也可以先手工建库再跑，见 docs/reference/database-schema.md §5", e);
        }
    }

    private static String databaseOf(DataSource dataSource) {
        return databaseOf(urlOf(dataSource));
    }

    /** 从 JDBC URL 取库名（不含查询参数）；没有库名返回空串。 */
    static String databaseOf(String url) {
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        int scheme = base.indexOf("//");
        int slash = base.indexOf('/', scheme < 0 ? 0 : scheme + 2);
        return slash < 0 ? "" : base.substring(slash + 1);
    }

    private static String urlOf(DataSource dataSource) {
        if (dataSource instanceof SimpleDataSource simple) {
            return simple.url;
        }
        throw new IllegalArgumentException("只支持本类的 SimpleDataSource：" + dataSource.getClass().getName());
    }

    /** 逐条执行脚本里的语句：忽略字符串字面量里的分号、{@code --} 行注释与块注释。 */
    private static void executeScript(Connection connection, String sql) throws SQLException {
        for (String statement : splitStatements(sql)) {
            try (java.sql.Statement jdbc = connection.createStatement()) {
                jdbc.execute(statement);
            }
        }
    }

    /**
     * 把脚本切成单条语句。
     *
     * <p><b>为什么不能直接 {@code split(";")}</b>：建表脚本里有 {@code COMMENT '…：min-max…'} 这种
     * 字符串字面量，切错会把一条 DDL 拦腰截断，报错点落在下一段上（看起来像语法错）。
     */
    static List<String> splitStatements(String sql) {
        List<String> statements = new java.util.ArrayList<>();
        StringBuilder current = new StringBuilder();
        int i = 0;
        while (i < sql.length()) {
            char c = sql.charAt(i);
            if (c == '\'') {
                current.append(c);
                i++;
                while (i < sql.length()) {
                    char d = sql.charAt(i);
                    current.append(d);
                    if (d == '\'') {
                        if (i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                            current.append('\'');
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    if (d == '\\' && i + 1 < sql.length()) {
                        current.append(sql.charAt(i + 1));
                        i += 2;
                        continue;
                    }
                    i++;
                }
                continue;
            }
            if (c == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-') {
                while (i < sql.length() && sql.charAt(i) != '\n') {
                    i++;
                }
                continue;
            }
            if (c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
                i += 2;
                while (i + 1 < sql.length() && !(sql.charAt(i) == '*' && sql.charAt(i + 1) == '/')) {
                    i++;
                }
                i = Math.min(i + 2, sql.length());
                continue;
            }
            if (c == ';') {
                addStatement(statements, current);
                current.setLength(0);
                i++;
                continue;
            }
            current.append(c);
            i++;
        }
        addStatement(statements, current);
        return statements;
    }

    private static void addStatement(List<String> statements, StringBuilder current) {
        String trimmed = current.toString().trim();
        if (!trimmed.isEmpty()) {
            statements.add(trimmed);
        }
    }

    private static Path schemaScript() {
        Path cwd = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
        List<Path> candidates = List.of(
                cwd.resolve("db").resolve("schema").resolve(WARZONE_SCHEMA_SCRIPT),
                cwd.resolve("..").resolve("db").resolve("schema").resolve(WARZONE_SCHEMA_SCRIPT),
                cwd.resolve("server-rpc").resolve("..").resolve("db").resolve("schema").resolve(WARZONE_SCHEMA_SCRIPT));
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate.normalize())) {
                return candidate.normalize();
            }
        }
        throw new IllegalStateException("找不到建表脚本 " + WARZONE_SCHEMA_SCRIPT + "（试过 " + candidates + "）");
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
        // 用例既可能从 game-platform/ 跑（IDE、手工 java），也可能从 game-platform/server-rpc/ 跑（Maven 模块目录），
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

    /**
     * 把 JDBC URL 的库名换掉，保留主机/端口/参数。
     * <p>用字符串手术而不是「再拼一个 URL」，是因为主机与参数（{@code useSSL} / {@code serverTimezone}）
     * 已经在 properties 里定好了，重拼会漏参数并让报错变成「时区错」这种与用例无关的形态。
     * <p>库名位置取的是 <b>authority 之后的第一个斜杠</b>：{@code jdbc:mysql://h:3306} 这种没有库名的
     * URL 里 {@code //} 自带斜杠，按「最后一个斜杠」找会把主机当成库名（2026-12-10 修）。
     */
    public static String withDatabase(String url, String database) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("properties 里没有 url，无法推导夹具库地址");
        }
        int query = url.indexOf('?');
        String base = query < 0 ? url : url.substring(0, query);
        String suffix = query < 0 ? "" : url.substring(query);
        int scheme = base.indexOf("//");
        int slash = base.indexOf('/', scheme < 0 ? 0 : scheme + 2);
        if (slash < 0) {
            return base + "/" + database + suffix;
        }
        return base.substring(0, slash + 1) + database + suffix;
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