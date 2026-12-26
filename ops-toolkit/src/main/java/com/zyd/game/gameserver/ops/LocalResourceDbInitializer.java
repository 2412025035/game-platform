package com.zyd.game.gameserver.ops;

import com.zyd.game.gameserver.ops.ddl.DdlScript;
import com.zyd.game.gameserver.ops.ddl.SqlStatementSplitter;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;

/**
 * <b>把本地库建起来</b>：执行 {@code game-platform/db/schema/} 下的脚本（含 {@code 90-external/}）。
 *
 * <h2>为什么不再依赖外部迁移链（2026-12-02，Stage 5 A5）</h2>
 * 早先的流程是「先跑 {@code server/db/**} 的迁移链（初始结构 + 30 多个增量），再套一层本地覆盖」。
 * 那条路径有三个问题：结构要「初始 CREATE + 一串 ALTER」合起来才读得懂；增量脚本里带着外部环境的
 * 库名与数据；每次改列都要在覆盖层里「先删列再插数据」，顺序一错就建不起来。
 * 现在资源库的结构由 {@code game-platform/db/schema/05-resource.schema.sql} 一份 CREATE 给出，
 * 本工具只做四件事：建库 → 按文件名顺序执行全部脚本 → 用仓库外口令填物理库账号 → 校验。
 *
 * <h2>目标库从哪来（脚本里没有 {@code USE}）</h2>
 * 每个脚本的目标库写在文件名里：{@code <NN>-<target>.<kind>.sql}。
 * 本工具按文件名解析 target 并 {@code setCatalog(target)} 后再执行；
 * {@code server} 目标（{@code 00-server.create-databases.sql}）不切库；
 * 分片目标（{@code user_z}）单独交给 {@link #applyPlayerSchema} 落到 {@code --player-db}。
 *
 * <h2>执行顺序</h2>
 * 按**相对路径**升序（与编号约定一致）：
 * {@code 00-} 建 game-platform 自己的库 → {@code 05-} 资源库结构 → {@code 10-}/{@code 11-}/{@code 13-} 业务表
 * → {@code 90-external/} 外部库结构（一个库一个文件）→ {@code 92-} 本地取值（必须最后）。
 *
 * <p><b>{@code 20-user_z.schema.sql} 不在这里执行</b>：它是玩家分片结构，要落到每个
 * {@code user_z<originZoneId>}（本地是 {@code user_z18}）。本工具在资源库脚本之后单独把它
 * 应用到 {@code --player-db} 指定的库。
 *
 * <p><b>本地专用库由本工具建</b>（不写进交付物 {@code 00-}）：8 个外部库、5 个空库、
 * 预留的 {@code zone_u18}。它们的名字与 {@code 92-resource.local-overlay.sql} 的
 * {@code logicdbsource} 行一一对应。
 *
 * <h2>安全约束（改这个类之前必读）</h2>
 * <ul>
 *   <li><b>只接受本机地址</b>：工具会建库并改写物理库账号，非 {@code 127.0.0.1} / {@code localhost}
 *       一律拒绝（要远端必须显式 {@code --allow-remote}）；</li>
 *   <li><b>只建不删</b>：本类不执行 {@code DROP DATABASE}，也不再接受 {@code --recreate}。
 *       删档重建必须走 {@link RecreateServerMain} 的 {@code --scope} + 逐字令牌流程；</li>
 *   <li><b>口令只从仓库外 properties 读</b>：命令行只有路径；日志不打印口令；</li>
 *   <li><b>语句逐条执行</b>：不依赖驱动的 {@code allowMultiQueries}（本模块不声明 JDBC 驱动）。</li>
 * </ul>
 *
 * <h2>用法</h2>
 * <pre>{@code
 * java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
 *      -cp "mainserver/target/classes;<依赖 jar>" \
 *      com.zyd.game.gameserver.ops.LocalResourceDbInitializer \
 *      --db-properties=C:/secure/platform-db.properties \
 *      --platform-db-dir=db
 * }</pre>
 * 退出码：{@code 0} 建好并校验通过；{@code 2} 参数错误；{@code 1} 执行失败（异常栈打 stderr）。
 *
 * <p><b>输出通道</b>：{@code System.out} 是<b>报告出口</b>（CLI 的产物），不是日志 ——
 * 与 {@code ResourceDbProbe} / {@code DdlBatchMain} 同一约定。
 */
public final class LocalResourceDbInitializer {

    /**
     * 玩家分片结构脚本（不含 {@code USE}，由 {@link #applyPlayerSchema} 落到 {@code user_z*}）。
     */
    private static final String PLAYER_SCHEMA_SCRIPT = "20-user_z.schema.sql";

    /**
     * 本地玩家分片库的默认名（与 {@code UserDbRouteTable#defaultAlias(18)} 一致）。
     */
    private static final String DEFAULT_PLAYER_DB = "user_z18";

    /**
     * 预留的本地单元分片库（当前无表；表落地后把 {@code zoneunit.ZoneDbName} 指过来）。
     */
    private static final String DEFAULT_ZONE_DB = "zone_u18";

    /**
     * 本地镜像里外部工程库名前缀：脚本里出现它就拒绝执行（见 {@link #rejectLegacyNames}）。
     */
    private static final String LEGACY_DB_PREFIX = "pjc5_";

    private static final String LOCAL_HOST_PATTERN = "jdbc:[a-z0-9]+://([^/:?]+)";

    private final Path schemaDir;

    private LocalResourceDbInitializer(Path schemaDir) {
        this.schemaDir = schemaDir;
    }

    public static void main(String[] args) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            printUsage();
            System.exit(2);
            return;
        }
        try {
            Path schemaDir = resolveSchemaDir(options.platformDbDir);
            new LocalResourceDbInitializer(schemaDir).run(options);
        } catch (IllegalArgumentException e) {
            System.err.println("参数/配置错误：" + e.getMessage());
            System.exit(2);
        } catch (Throwable t) {
            System.err.println("建库失败：" + t);
            t.printStackTrace();
            System.exit(1);
        }
    }

    /**
     * 本地要补建的非交付物库（外部库 + 空库 + 预留单元分片库）。
     */
    private static List<String> localDatabaseNames() {
        List<String> names = new ArrayList<String>(OpenServerMain.LOCAL_EXTERNAL_DBS);
        names.addAll(OpenServerMain.LOCAL_EMPTY_DBS);
        names.add(DEFAULT_ZONE_DB);
        return names;
    }

    // ------------------------------------------------------------------ 步骤

    private static boolean tableExists(Connection connection, String database, String table) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            ps.setString(1, database);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private static void requireColumn(Connection connection, String table, String column) throws SQLException {
        if (!columnExists(connection, table, column)) {
            throw new IllegalStateException("资源库结构不对：" + table + " 缺列 " + column
                    + "（05-resource.schema.sql 没生效？）");
        }
    }

    private static void rejectColumn(Connection connection, String table, String column) throws SQLException {
        if (columnExists(connection, table, column)) {
            throw new IllegalStateException("资源库结构不对：" + table + " 仍有已删除的列 " + column
                    + "（旧迁移链建的库？用 RecreateServerMain --scope=zone --confirm=<令牌> 重建）");
        }
    }

    private static boolean columnExists(Connection connection, String table, String column) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?"
                        + " AND COLUMN_NAME = ?")) {
            ps.setString(1, OpenServerMain.RESOURCE_DB);
            ps.setString(2, table);
            ps.setString(3, column);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        }
    }

    private static void printCount(Connection connection, String table) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM `" + table + "`")) {
            if (rs.next()) {
                System.out.println("  " + table + "=" + rs.getInt(1));
            }
        }
    }

    private static void exec(Connection connection, String sql) throws SQLException {
        if (sql == null || sql.isBlank()) {
            return;
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /**
     * 拦下带外部工程库名前缀的脚本（本地镜像的库名不带前缀）。
     *
     * <p>以前这里是<b>静默改写</b>（把 {@code pjc5_} 删掉再执行）：那会让「有人把外部迁移脚本临时放进
     * schema 目录」看起来一切正常，而实际执行的 SQL 已经和磁盘上的文件不一致。现在改为当场失败，
     * 让错误发生在第一条 SQL 之前，并且指名是哪个脚本。
     *
     * @param sql    脚本内容
     * @param source 脚本名（只用于错误信息）
     * @return 原样返回 {@code sql}（没有前缀时）
     * @throws IllegalArgumentException 脚本里出现 {@link #LEGACY_DB_PREFIX}
     */
    static String rejectLegacyNames(String sql, String source) {
        if (sql != null && sql.contains(LEGACY_DB_PREFIX)) {
            throw new IllegalArgumentException("脚本 " + source + " 含外部库名前缀 `" + LEGACY_DB_PREFIX
                    + "`：本地镜像的库名不带前缀。请把脚本里的库名改成目标名，不要靠运行时改写"
                    + "（改写会让执行的 SQL 与磁盘文件不一致）");
        }
        return sql;
    }

    private static String readUtf8(Path file) {
        try {
            return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("读脚本失败：" + file, e);
        }
    }

    private static Properties loadProperties(Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalized)) {
            throw new IllegalArgumentException("找不到 --db-properties 文件：" + normalized);
        }
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(normalized, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了 --db-properties 文件：" + normalized, e);
        }
        return properties;
    }

    private static String require(Properties properties, String key, Path source) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("--db-properties 文件缺少键「" + key + "」：" + source
                    + "（需要 url / user / password）");
        }
        return value.trim();
    }

    // ------------------------------------------------------------------ 工具

    /**
     * 只接受本机地址：工具会建库并改写物理库账号，误指向共享实例会污染别人的部署。
     */
    private static void requireLocal(String url) {
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile(LOCAL_HOST_PATTERN).matcher(url);
        if (!matcher.find()) {
            throw new IllegalArgumentException("认不出 URL 里的主机：" + url);
        }
        String host = matcher.group(1);
        boolean local = "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "::1".equals(host);
        if (!local) {
            throw new IllegalArgumentException("拒绝在非本机地址上建库/改账号：host=" + host
                    + "。确认要远端执行时加 --allow-remote");
        }
    }

    /**
     * 解析 {@code db/schema} 目录：允许传 {@code game-platform/db}、{@code game-platform/db/schema}
     * 或相对路径；找不到时给出尝试过的候选。
     */
    static Path resolveSchemaDir(Path platformDbDir) {
        Path base = platformDbDir.toAbsolutePath().normalize();
        List<Path> candidates = new ArrayList<Path>();
        candidates.add(base.resolve("schema"));
        candidates.add(base);
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate) && hasSql(candidate)) {
                return candidate;
            }
        }
        throw new IllegalArgumentException("找不到建表脚本目录，试过：" + candidates);
    }

    private static boolean hasSql(Path dir) {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream.anyMatch(file -> file.getFileName().toString().toLowerCase(java.util.Locale.ROOT)
                    .endsWith(".sql"));
        } catch (IOException e) {
            return false;
        }
    }

    private static void printUsage() {
        System.err.println("用法：LocalResourceDbInitializer [--db-properties=<properties>]"
                + " [--platform-db-dir=db] [--player-db=user_z18] [--allow-remote]");
        System.err.println("  （不写 --db-properties 时读工作目录 ops.properties 的 dbProperties）");
        System.err.println("  --db-properties   含 url / user / password 的仓库外 properties（连本机 MySQL）");
        System.err.println("  --platform-db-dir 含 schema/ 的目录（缺省 db，即 game-platform/db）");
        System.err.println("  --player-db       本地玩家分片库名（缺省 " + DEFAULT_PLAYER_DB
                + "；20-user_z.schema.sql 会应用到这里）");
        System.err.println("  --allow-remote    允许非本机地址（会建库并改写 physicaldbsource 账号）");
        System.err.println("  （本工具只建不删；删档重建用 RecreateServerMain --scope=zone|player|all --confirm=<令牌>）");
    }

    private void run(Options options) throws Exception {
        Properties properties = loadProperties(options.dbProperties);
        String url = require(properties, "url", options.dbProperties);
        String user = require(properties, "user", options.dbProperties);
        String password = properties.getProperty("password", "");
        String driver = properties.getProperty("driver", "").trim();
        if (!options.allowRemote) {
            requireLocal(url);
        }
        OpenServerMain.preflightNonDestructiveScripts(schemaDir, true, null, false);
        if (!driver.isEmpty()) {
            try {
                Class.forName(driver);
            } catch (ClassNotFoundException e) {
                throw new IllegalArgumentException("驱动类不在 classpath：" + driver
                        + "（驱动不进本模块依赖，由部署方提供）", e);
            }
        }
        System.out.println("schemaDir=" + schemaDir);
        System.out.println("url=" + url);
        System.out.println("user=" + user);
        try (Connection connection = DriverManager.getConnection(url, user, password)) {
            prepareResourceDb(connection);
            createLocalDatabases(connection, options.playerDb);
            applySchemaScripts(connection);
            applyPlayerSchema(connection, options.playerDb);
            applyExternalUserSchemaToPlayerDb(connection, options.playerDb);
            fillPhysicalDbAccount(connection, user, password);
            verify(connection, options.playerDb);
        }
    }

    private void prepareResourceDb(Connection connection) throws SQLException {
        exec(connection, "CREATE DATABASE IF NOT EXISTS `" + OpenServerMain.RESOURCE_DB
                + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci");
        System.out.println("database=" + OpenServerMain.RESOURCE_DB);
    }

    /**
     * 按文件名升序执行 {@code schema/*.sql}（含 {@code 92-}：它现在只灌本地取值）。
     *
     * <p><b>为什么一个文件都找不到就失败</b>：静默执行 0 个脚本会让人以为「库建好了」，
     * 而错误要到第一次查询才暴露。
     */
    private void applySchemaScripts(Connection connection) throws SQLException {
        List<Path> scripts = listSchemaScripts();
        for (Path script : scripts) {
            DdlScript parsed = DdlScript.ofFile(script.getFileName().toString(), readUtf8(script));
            if (parsed.sharded()) {
                // 玩家分片结构要落到 user_z*，不能跟着资源库的 setCatalog 建到 resource 里。
                continue;
            }
            List<String> statements = SqlStatementSplitter.split(
                    rejectLegacyNames(parsed.text(), script.getFileName().toString()));
            if (statements.isEmpty()) {
                System.out.println("skipped(empty) " + script.getFileName());
                continue;
            }
            OpenServerMain.assertNonDestructive(statements, script.getFileName().toString());
            // 目标库来自文件名（<NN>-<target>.<kind>.sql）；server 目标不切库（只建库）。
            if (!parsed.serverTarget()) {
                connection.setCatalog(parsed.target());
            }
            for (String statement : statements) {
                exec(connection, statement);
            }
            System.out.println("applied " + script.getFileName() + " -> "
                    + (parsed.serverTarget() ? "(server)" : parsed.target())
                    + " (" + statements.size() + " 条语句)");
        }
    }

    /**
     * 建出本地开发用的**非交付物**库（外部库 + 空库 + 预留的单元分片库）。
     *
     * <p><b>为什么在工具里建而不是写进 schema 脚本</b>：这些库不是交付物（生产由外部迁移链 /
     * 部署方提供），写进 {@code 00-server.create-databases.sql} 会把本地名字带进生产。
     * 工具是「建本地库」的入口，这些库名与 {@code 92-resource.local-overlay.sql} 里的
     * {@code logicdbsource} 行一一对应。
     *
     * <p>{@code user_z18} 不在这里：它由 {@link #applyPlayerSchema} 建（{@code --player-db}）。
     */
    private void createLocalDatabases(Connection connection, String playerDb) throws SQLException {
        List<String> names = localDatabaseNames();
        for (String name : names) {
            if (name.equalsIgnoreCase(playerDb)) {
                continue;
            }
            exec(connection, "CREATE DATABASE IF NOT EXISTS `" + name
                    + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci");
        }
        System.out.println("localDatabases=" + names.size() + " " + names);
    }

    /**
     * 把玩家分片结构应用到本地分片库（{@code --player-db}，默认 {@code user_z18}）。
     *
     * <p><b>为什么单独一步</b>：{@code 20-user_z.schema.sql} 不含 {@code USE}（它要被
     * {@code DdlBatchMain --scope=user} 应用到每一个 {@code user_z*}），
     * 若跟着资源库那一遍执行，会落到 {@code resource} 里。
     *
     * <p>幂等：脚本全是 {@code CREATE TABLE IF NOT EXISTS}，重复执行不改已有表。
     */
    private void applyPlayerSchema(Connection connection, String playerDb) throws SQLException {
        Path script = schemaDir.resolve(PLAYER_SCHEMA_SCRIPT);
        if (!Files.isRegularFile(script)) {
            throw new IllegalStateException("找不到玩家分片结构脚本：" + script
                    + "（schemaDir=" + schemaDir + "）");
        }
        List<String> statements = SqlStatementSplitter.split(readUtf8(script));
        if (statements.isEmpty()) {
            throw new IllegalStateException("玩家分片结构脚本里没有可执行语句：" + script);
        }
        OpenServerMain.assertNonDestructive(statements, PLAYER_SCHEMA_SCRIPT);
        exec(connection, "CREATE DATABASE IF NOT EXISTS `" + playerDb
                + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci");
        connection.setCatalog(playerDb);
        try {
            for (String statement : statements) {
                exec(connection, statement);
            }
        } finally {
            connection.setCatalog(OpenServerMain.RESOURCE_DB);
        }
        System.out.println("applied " + script.getFileName() + " -> " + playerDb
                + " (" + statements.size() + " 条语句)");
    }

    /**
     * 外部 user.schema.sql 同时包含账号登录主表与 majesty 角色名。当前 UserDAO 按 userId
     * 路由到 user_z&lt;originZoneId&gt;，所以本地默认分片也必须有这些表；只建外部 user 库
     * 会让角色列表在真实路由上报「表不存在」。多区服环境需对每个 user_z* 执行同一脚本。
     */
    private void applyExternalUserSchemaToPlayerDb(Connection connection, String playerDb) throws SQLException {
        Path script = schemaDir.resolve("90-external").resolve("user.schema.sql");
        if (!Files.isRegularFile(script)) {
            throw new IllegalStateException("找不到外部用户结构脚本：" + script);
        }
        List<String> statements = SqlStatementSplitter.split(readUtf8(script));
        OpenServerMain.assertNonDestructive(statements, script.getFileName().toString());
        connection.setCatalog(playerDb);
        try {
            for (String statement : statements) {
                exec(connection, statement);
            }
        } finally {
            connection.setCatalog(OpenServerMain.RESOURCE_DB);
        }
        System.out.println("applied " + script.getFileName() + " -> " + playerDb
                + " (" + statements.size() + " 条语句)");
    }

    private List<Path> listSchemaScripts() {
        List<Path> scripts = new ArrayList<Path>();
        // 递归：90-external/ 子目录里是外部库的结构（一个库一个文件）。
        try (Stream<Path> stream = Files.walk(schemaDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(file -> file.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".sql"))
                    .forEach(scripts::add);
        } catch (IOException e) {
            throw new UncheckedIOException("列目录失败：" + schemaDir, e);
        }
        if (scripts.isEmpty()) {
            throw new IllegalArgumentException("在 " + schemaDir + " 下没找到建表脚本");
        }
        // 按相对路径排序：00- < 05- < … < 90-external/… < 92-（数字前缀保证总顺序）。
        scripts.sort((left, right) -> relativeName(left).compareTo(relativeName(right)));
        return scripts;
    }

    private String relativeName(Path script) {
        return schemaDir.relativize(script).toString().replace('\\', '/');
    }

    /**
     * 把物理库账号填成本机账号。
     *
     * <p>为什么不写进 SQL：{@code game-platform/db/**} 不允许出现口令（仓库规则 §八）。
     * 口令只从仓库外的 properties 来，只作为 {@code PreparedStatement} 参数出现。
     *
     * <p>三档账号都填同一个：本机没有「只读 / 主从」的区分，留空会让
     * {@code ResourceDbConfigLoader} 解析 {@code user/password} 时失败。
     */
    private void fillPhysicalDbAccount(Connection connection, String user, String password) throws SQLException {
        String account = user + "/" + password;
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE `physicaldbsource` SET `AccountLevel1` = ?, `AccountLevel2` = ?, "
                        + "`AccountLevel3` = ? WHERE `Name` = 'rds001'")) {
            ps.setString(1, account);
            ps.setString(2, account);
            ps.setString(3, account);
            int updated = ps.executeUpdate();
            if (updated == 0) {
                throw new IllegalStateException("physicaldbsource 里没有 rds001 这一行 —— "
                        + "92-resource.local-overlay.sql 没执行成功？");
            }
            System.out.println("physicaldbsource_updated=" + updated);
        }
    }

    /**
     * 校验：表齐全、且 A1/A2 的列确实在（这两处正是旧迁移链与当前代码不一致的地方）。
     *
     * <p>校验失败<b>直接抛</b>：这份库看起来建成了、但代码连不上（或读不到归属列），
     * 那种状态比「建库失败」更难查。
     */
    private void verify(Connection connection, String playerDb) throws SQLException {
        String[] requiredTables = {"resourceconf", "logicdbsource", "physicaldbsource", "redissource",
                "redisresourceconf", "commonconfig", "packagestateconfig", "idgenerator", "idgeneratorw",
                "zoneconfig", "zoneunit", "zonemergerecord", "nodeconfig", "zonestate", "zoneplatformstate",
                "zone_user_seq", "zone_register_counter", "zone_register_reservation"};
        List<String> missing = new ArrayList<String>();
        for (String table : requiredTables) {
            if (!tableExists(connection, OpenServerMain.RESOURCE_DB, table)) {
                missing.add(table);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("资源库缺表：" + missing + "（schemaDir=" + schemaDir + "）");
        }
        requireColumn(connection, "zoneconfig", "UserDbAlias");
        requireColumn(connection, "zoneunit", "NodeId");
        rejectColumn(connection, "zoneconfig", "HostPort4MainServer");
        rejectColumn(connection, "zoneunit", "UserIdRanges");

        String[] playerTables = {"user_item", "user_item_ledger", "user_item_command", "user_mail",
                "user_mail_seq", "mail_broadcast_state"};
        List<String> missingPlayer = new ArrayList<String>();
        for (String table : playerTables) {
            if (!tableExists(connection, playerDb, table)) {
                missingPlayer.add(table);
            }
        }
        if (!missingPlayer.isEmpty()) {
            throw new IllegalStateException("玩家分片库 " + playerDb + " 缺表：" + missingPlayer
                    + "（20-user_z.schema.sql 没生效？schemaDir=" + schemaDir + "）");
        }

        System.out.println("tables=" + requiredTables.length);
        System.out.println("playerTables=" + playerTables.length + " (" + playerDb + ")");
        printCount(connection, "resourceconf");
        printCount(connection, "logicdbsource");
        printCount(connection, "physicaldbsource");
        printCount(connection, "redissource");
        printCount(connection, "redisresourceconf");
        printCount(connection, "commonconfig");
        printCount(connection, "idgenerator");
        printCount(connection, "idgeneratorw");
        printCount(connection, "nodeconfig");
        printCount(connection, "zoneunit");
        printCount(connection, "zoneconfig");
        printCount(connection, "zone_user_seq");
        System.out.println("VERIFY_OK");
    }

    /**
     * 命令行参数。
     */
    static final class Options {

        Path dbProperties;

        Path platformDbDir;

        /**
         * 本地玩家分片库名（{@code 20-user_z.schema.sql} 的目标）。
         */
        String playerDb = DEFAULT_PLAYER_DB;

        boolean allowRemote;

        static Options parse(String[] args) {
            Options options = new Options();
            if (args != null) {
                for (String arg : args) {
                    if (arg == null) {
                        continue;
                    }
                    if (arg.startsWith("--db-properties=")) {
                        options.dbProperties = Paths.get(value(arg, "--db-properties="));
                    } else if (arg.startsWith("--platform-db-dir=")) {
                        options.platformDbDir = Paths.get(value(arg, "--platform-db-dir="));
                    } else if (arg.startsWith("--player-db=")) {
                        options.playerDb = requireIdentifier(value(arg, "--player-db="), "--player-db");
                    } else if ("--recreate".equals(arg)) {
                        throw new IllegalArgumentException("--recreate 已移除：本工具只做基础初始化、不删库。"
                                + "删档重建请用 RecreateServerMain --scope=zone|player|all，"
                                + "先不带 --confirm 运行获取令牌，再逐字复制到 --confirm=<token>");
                    } else if ("--allow-remote".equals(arg)) {
                        options.allowRemote = true;
                    } else {
                        throw new IllegalArgumentException("不认识的参数：" + arg);
                    }
                }
            }
            if (options.dbProperties == null) {
                options.dbProperties = OpsEnv.dbProperties();
            }
            if (options.dbProperties == null) {
                throw new IllegalArgumentException(OpsEnv.hint("dbProperties", "--db-properties"));
            }
            if (options.platformDbDir == null) {
                Path schemaDir = OpsEnv.schemaDir();
                options.platformDbDir = schemaDir == null ? Paths.get("db") : schemaDir;
            }
            return options;
        }

        /**
         * 库名会拼进 {@code CREATE DATABASE} 语句，只允许标识符字符。
         */
        private static String requireIdentifier(String value, String flag) {
            if (!value.matches("[A-Za-z0-9_]+")) {
                throw new IllegalArgumentException(flag + " 只允许字母、数字与下划线：" + value);
            }
            return value;
        }

        private static String value(String arg, String prefix) {
            String value = arg.substring(prefix.length()).trim();
            if (value.isEmpty()) {
                throw new IllegalArgumentException(prefix + " 的值不能为空");
            }
            return value;
        }
    }
}
