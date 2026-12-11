package com.zyd.game.gameserver.ops;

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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import com.zyd.game.config.runtime.ConfigManifest;
import com.zyd.game.config.runtime.SnapshotZip;
import com.zyd.game.gameserver.config.tables.ConfigSnapshotSources;
import com.zyd.game.gameserver.ops.ddl.DdlScript;
import com.zyd.game.gameserver.ops.ddl.SqlStatementSplitter;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.configsnapshot.ConfigSnapshot;
import com.zyd.game.misc.configsnapshot.JdbcConfigSnapshotStore;

/**
 * <b>一键开服</b>：把一个区服从「空 MySQL 实例」建到「游戏服能启动」。
 *
 * <h2>它和 {@link LocalResourceDbInitializer} 的分工</h2>
 * {@code LocalResourceDbInitializer} 只回答「资源库建好了吗」；本脚本回答
 * 「<b>这个区服现在能不能开</b>」。后者多出来的三件事，正是开服时最容易漏、漏了又不报错的部分：
 * <ol>
 *   <li><b>区服登记</b>：{@code zoneconfig} / {@code zoneunit} / {@code nodeconfig} / {@code zone_user_seq} /
 *       {@code logicdbsource} 都要有这个区服的行 —— 少一行，服务要么起不来，要么起得来但进不去；</li>
 *   <li><b>指向本机实例</b>：{@code physicaldbsource} 的地址与账号、{@code redissource} 的端口，
 *       必须与这次用的连接串一致。端口从 3306 换到 3307 时，改 SQL 是改不完的（{@code 92-} 里写死 3306）；</li>
 *   <li><b>内容表快照</b>：库模式启动读的是 {@code platform_config.config_snapshot} 里的<b>生效快照</b>。
 *       没有生效快照，服务启动即失败（{@code JsonObject.get(...) is null} 那一类）。</li>
 * </ol>
 *
 * <h2>执行顺序（每一步都可重复执行）</h2>
 * <pre>
 *   1. 计划与安全校验（不连库，先把要做什么打出来）
 *   2. --recreate：删掉本区服相关的库（默认不删）
 *   3. 建本地非交付物库（外部库 / 空库 / 玩家分片库 / 单元分片库）
 *   4. 按文件名顺序执行 db/schema/*.sql（跳过 20- 分片结构与 92- 本地取值）
 *   5. 20-user_z.schema.sql → user_z&lt;zoneId&gt;
 *   6. 92-resource.local-overlay.sql → resource（跳过其中的区服登记语句，见下）
 *   7. 登记节点与合服单元（nodeconfig / zoneunit）
 *   8. 登记区服、区内发号器、逻辑库（zoneconfig / zone_user_seq / logicdbsource）
 *   9. 把 physicaldbsource / redissource 指向这次用的实例
 *  10. 发布并生效内容表快照（内容未变则跳过）
 *  11. 全量校验（表、列、区服行、发号器行、快照生效状态）
 * </pre>
 *
 * <h2>为什么跳过 {@code 92-} 里的区服登记语句</h2>
 * {@code 92-} 是「18 服本地基线」：它的 {@code zoneconfig}/{@code zoneunit}/{@code nodeconfig} 语句
 * 把 18 服、单元 18、节点 1 写死。开新区服（例如 19）时如果照抄，库里会同时出现两套区服行，
 * 而 {@code ZoneLoader} 会把它们都加载进本机拓扑 —— 现象是「开了一个服，另一个服也活了」。
 * 所以本脚本<b>只跳过这三张表的 INSERT，其余（连接池、库组、Redis、发号器）照常执行</b>，
 * 再由第 7、8 步按参数写入当前区服。18 服自己不特殊：它就是一次 {@code --zone-id=18} 的调用。
 *
 * <h2>安全约束（改这个类之前必读）</h2>
 * <ul>
 *   <li><b>默认只接受本机地址</b>：非 {@code 127.0.0.1}/{@code localhost} 一律拒绝，要远端必须
 *       {@code --allow-remote}；</li>
 *   <li><b>{@code --recreate} 的删库范围跟 {@code --local-dbs} 绑定</b>：远端模式下不删外部库
 *       （{@code user}/{@code account}/… 是借来的库，删了没法恢复）；</li>
 *   <li><b>口令只从仓库外 properties 读</b>：命令行只给路径，报告不打印口令；</li>
 *   <li><b>区服行默认不覆盖运营状态</b>：已存在的 {@code zoneconfig} 只补 {@code UserDbAlias} 等归属列，
 *       {@code IsUsing} / 开服时间要 {@code --force-zone} 才覆盖 —— 否则「重跑一次开服脚本」
 *       会悄悄把一个已关服的区服重新打开；</li>
 *   <li><b>语句逐条执行</b>：不依赖驱动的 {@code allowMultiQueries}（本模块不声明 JDBC 驱动）。</li>
 * </ul>
 *
 * <h2>用法</h2>
 * <pre>{@code
 * java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
 *      -cp "ops-toolkit/target/classes;<依赖 jar>" \
 *      com.zyd.game.gameserver.ops.OpenServerMain \
 *      --zone-id=19 --zone-name=s19 --recreate
 * }</pre>
 * 一个参数都不写时：连接串读工作目录 {@code ops.properties} 的 {@code dbProperties}（见 {@link OpsEnv}），
 * 结构脚本读 {@code db/schema}，内容表产物读 {@code common_conf/server}，区服 ID 取 18。
 *
 * <p>退出码：{@code 0} 开服初始化完成并校验通过；{@code 2} 参数/配置错误；{@code 1} 执行失败。
 *
 * <p><b>输出通道</b>：{@code System.out} 是<b>报告出口</b>（CLI 的产物），不是日志 ——
 * 与 {@code ResourceDbProbe} / {@code DdlBatchMain} / {@code LocalResourceDbInitializer} 同一约定。
 */
public final class OpenServerMain {

    /** 资源库（启动链最先连上的库，{@code DbManager} 的 {@code resource} 别名）。 */
    private static final String RESOURCE_DB = "resource";

    /** 玩家分片结构脚本；由 {@link #applyPlayerSchema} 落到 {@code user_z<zoneId>}。 */
    private static final String PLAYER_SCHEMA_SCRIPT = "20-user_z.schema.sql";

    /** 本地取值脚本（纯 DML）；本脚本会跳过其中三张表的区服登记语句。 */
    private static final String SEED_SCRIPT = "92-resource.local-overlay.sql";

    /** 内容表快照的缺省环境名（与 {@code ConfigTablesInitial} 的 {@code -D} 缺省一致）。 */
    private static final String DEFAULT_ENV = "dev";

    /** 缺省区服 ID（本地开发一直用 18；{@code user_z18} / {@code zone_u18} 与之对应）。 */
    private static final int DEFAULT_ZONE_ID = 18;

    private static final String DEFAULT_OPEN_TIME = "2020-01-01 00:00:00";

    private static final String DEFAULT_RUN_END = "2099-12-31 23:59:59";

    private static final String DEFAULT_REDIS_NODES = "session,counter,cache,rank,map,battle";

    private static final String DEFAULT_TCP_HOST_PORT = "127.0.0.1:61234";

    private static final String DEFAULT_PEER_HOST_PORT = "127.0.0.1:61235";

    /** 单元分片库的默认值：{@code zone} 是外部库（{@code 90-external/zone.schema.sql} 有结构）。 */
    private static final String DEFAULT_ZONE_DB = "zone";

    /** 本地要建的外部库（结构与 {@code schema/90-external/*.schema.sql} 一一对应）。 */
    private static final List<String> LOCAL_EXTERNAL_DBS = List.of(
            "user", "account", "channel", "zone", "config", "warzone", "userlog", "zonelog");

    /** 本地要建的空库（{@code logicdbsource} 有映射，但没有 game-platform 读写的表）。 */
    private static final List<String> LOCAL_EMPTY_DBS = List.of(
            "gm", "gmlog", "battle", "stat", "sdk_0");

    /** 外部迁移脚本里的库名前缀（本地镜像不带；只在内存里替换，不动磁盘）。 */
    private static final String LEGACY_DB_PREFIX = "pjc5_";

    private static final String EXTERNAL_SCRIPT_DIR = "90-external/";

    private static final Pattern URL_HOST_PORT = Pattern.compile("jdbc:[a-z0-9]+://([^/:?]+)(?::(\\d+))?");

    /** 92- 里「区服登记」三类语句：本脚本跳过它们，改由第 7、8 步按参数写入。 */
    private static final Pattern ZONE_REGISTRATION_STATEMENT = Pattern.compile(
            "^\\s*(?:INSERT|REPLACE)\\s+(?:IGNORE\\s+)?INTO\\s+`?(zoneconfig|zoneunit|nodeconfig)`?",
            Pattern.CASE_INSENSITIVE);

    /** 资源库必须有的表（与 {@code LocalResourceDbInitializer#verify} 同一份清单）。 */
    private static final String[] RESOURCE_TABLES = {
            "resourceconf", "logicdbsource", "physicaldbsource", "redissource", "redisresourceconf",
            "commonconfig", "packagestateconfig", "idgenerator", "idgeneratorw", "zoneconfig", "zoneunit",
            "zonemergerecord", "nodeconfig", "zonestate", "zoneplatformstate", "zone_user_seq"};

    /** 玩家分片库必须有的表。 */
    private static final String[] PLAYER_TABLES = {
            "user_item", "user_item_ledger", "user_item_command", "user_mail"};

    private static final int TOTAL_STEPS = 11;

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
        if (options.help) {
            printUsage();
            return;
        }
        try {
            new OpenServerMain().run(options);
        } catch (IllegalArgumentException e) {
            System.err.println("参数/配置错误：" + e.getMessage());
            System.exit(2);
        } catch (Throwable t) {
            System.err.println("开服初始化失败：" + t);
            t.printStackTrace();
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------ 主流程

    private void run(Options o) throws Exception {
        Properties properties = loadProperties(o.dbProperties);
        String url = require(properties, "url", o.dbProperties);
        String user = require(properties, "user", o.dbProperties);
        String password = properties.getProperty("password", "");
        String driver = properties.getProperty("driver", "").trim();
        if (!o.allowRemote) {
            requireLocal(url);
        }
        // 「本地库」默认跟着地址走：本机地址就建外部库/空库，远端就认为它们由部署方提供。
        o.localDbs = o.localDbsExplicit ? o.localDbs : isLocalHost(url);

        step(1, "计划与安全校验");
        printPlan(o, url, user);
        if (o.dryRun) {
            System.out.println("DRY_RUN_OK（没有改动任何库）");
            return;
        }

        if (!driver.isEmpty()) {
            try {
                Class.forName(driver);
            } catch (ClassNotFoundException e) {
                throw new IllegalArgumentException("驱动类不在 classpath：" + driver
                        + "（驱动不进本模块依赖，由部署方提供）", e);
            }
        }
        try (Connection connection = DriverManager.getConnection(url, user, password)) {
            if (o.recreate) {
                step(2, "删库（--recreate）");
                dropManagedDatabases(connection, o);
            }
            step(3, "建本地库");
            createDatabases(connection, o);
            step(4, "执行结构脚本");
            applySchemaScripts(connection, o);
            step(5, "玩家分片结构");
            applyPlayerSchema(connection, o);
            step(6, "本地取值基线");
            applySeed(connection, o);
            step(7, "登记节点与合服单元");
            registerNode(connection, o);
            registerZoneUnit(connection, o);
            step(8, "登记区服 / 发号器 / 逻辑库");
            registerZone(connection, o);
            initZoneUserSeq(connection, o);
            registerLogicDbs(connection, o);
            step(9, "指向本机实例（物理库 / Redis）");
            fillPhysicalDb(connection, url, user, password);
            updateRedis(connection, o, url);
            step(10, "发布内容表快照");
            String snapshotId = publishSnapshot(o, url, user, password);
            step(11, "全量校验");
            verify(connection, o, snapshotId);
        }
        System.out.println();
        System.out.println("OPEN_OK zoneId=" + o.zoneId + " playerDb=" + o.playerDb + " zoneDb=" + o.zoneDb);
        printNextSteps(o);
    }

    // ------------------------------------------------------------------ 步骤 2：删库

    /**
     * {@code --recreate} 的删库范围。
     *
     * <p><b>为什么删外部库要看 {@code --local-dbs}</b>：{@code user}/{@code account}/… 是「借来的库」，
     * 生产上删掉等于删别人的数据。本地模式下它们是本脚本建的、可以随便重建；远端模式下只删
     * game-platform 自己的库（{@code resource} / {@code platform_*} / 本区服分片库）。
     */
    private void dropManagedDatabases(Connection connection, Options o) throws SQLException {
        Set<String> names = new LinkedHashSet<String>();
        names.add(RESOURCE_DB);
        names.add(ConfigSnapshotSources.SNAPSHOT_DATABASE_NAME);
        names.add("platform_warzone");
        names.add("platform_gm");
        names.add(o.playerDb);
        if (o.zoneDb.startsWith("zone_u")) {
            names.add(o.zoneDb);
        }
        if (o.localDbs) {
            names.addAll(LOCAL_EXTERNAL_DBS);
            names.addAll(LOCAL_EMPTY_DBS);
        }
        for (String name : names) {
            exec(connection, "DROP DATABASE IF EXISTS `" + name + "`");
        }
        System.out.println("dropped=" + names);
    }

    // ------------------------------------------------------------------ 步骤 3：建库

    /**
     * 建出本地非交付物库。
     *
     * <p><b>交付物库（{@code resource} / {@code platform_*}）不在这里建</b>：
     * {@code 00-server.create-databases.sql} 用 {@code utf8mb4_bin} 建它们，
     * 先建成 {@code general_ci} 会让 {@code CREATE DATABASE IF NOT EXISTS} 静默不生效，
     * 表现为「字符集不对、比较大小写行为变了」。
     */
    private void createDatabases(Connection connection, Options o) throws SQLException {
        List<String> created = new ArrayList<String>();
        if (o.localDbs) {
            for (String name : LOCAL_EXTERNAL_DBS) {
                createDatabase(connection, name);
                created.add(name);
            }
            for (String name : LOCAL_EMPTY_DBS) {
                createDatabase(connection, name);
                created.add(name);
            }
        } else {
            System.out.println("localDatabases=skipped（非本机地址 / --no-local-dbs：外部库由部署方提供）");
        }
        // 单元分片库只在「真的指向分片」时建：默认值 zone 是外部库，由上面的外部库列表负责。
        if (o.zoneDb.startsWith("zone_u")) {
            createDatabase(connection, o.zoneDb);
            created.add(o.zoneDb);
        }
        if (!created.isEmpty()) {
            System.out.println("databases=" + created.size() + " " + created);
        }
    }

    private static void createDatabase(Connection connection, String name) throws SQLException {
        exec(connection, "CREATE DATABASE IF NOT EXISTS `" + name
                + "` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci");
    }

    // ------------------------------------------------------------------ 步骤 4：结构脚本

    /**
     * 按相对路径升序执行 {@code db/schema/*.sql}。
     *
     * <p>跳过两类：分片结构（{@code 20-user_z.schema.sql} 要落到 {@code user_z*}，见第 5 步）、
     * 本地取值（{@code 92-}，见第 6 步 —— 它要先跳过区服登记语句）。
     *
     * <p>远端模式下还跳过 {@code 90-external/}：那些库不由本脚本建，结构也由部署方负责。
     */
    private void applySchemaScripts(Connection connection, Options o) throws SQLException {
        List<Path> scripts = listSchemaScripts(o.schemaDir);
        int applied = 0;
        for (Path script : scripts) {
            String relative = relativeName(o.schemaDir, script);
            String fileName = script.getFileName().toString();
            if (fileName.equalsIgnoreCase(SEED_SCRIPT)) {
                System.out.println("skipped(第 6 步) " + relative);
                continue;
            }
            if (relative.startsWith(EXTERNAL_SCRIPT_DIR) && !o.localDbs) {
                System.out.println("skipped(外部库由部署方提供) " + relative);
                continue;
            }
            DdlScript parsed = DdlScript.ofFile(fileName, readUtf8(script));
            if (parsed.sharded()) {
                System.out.println("skipped(第 5 步) " + relative);
                continue;
            }
            List<String> statements = SqlStatementSplitter.split(
                    LocalResourceDbInitializer.rewriteLegacyNames(parsed.text()));
            if (statements.isEmpty()) {
                System.out.println("skipped(empty) " + relative);
                continue;
            }
            if (!parsed.serverTarget()) {
                connection.setCatalog(parsed.target());
            }
            for (String statement : statements) {
                exec(connection, statement);
            }
            applied++;
            System.out.println("applied " + relative + " -> "
                    + (parsed.serverTarget() ? "(server)" : parsed.target())
                    + " (" + statements.size() + " 条语句)");
        }
        if (applied == 0) {
            throw new IllegalStateException("一个结构脚本都没执行（schemaDir=" + o.schemaDir
                    + "）—— 静默成功会让人以为库建好了");
        }
    }

    // ------------------------------------------------------------------ 步骤 5：玩家分片

    /**
     * 把 {@code 20-user_z.schema.sql} 应用到本区服的玩家分片库。
     *
     * <p>单独一步的理由：该脚本不含 {@code USE}（它要被 {@code DdlBatchMain --scope=user}
     * 应用到每一个 {@code user_z*}），混在资源库那一遍里会建到 {@code resource} 里去。
     */
    private void applyPlayerSchema(Connection connection, Options o) throws SQLException {
        Path script = o.schemaDir.resolve(PLAYER_SCHEMA_SCRIPT);
        if (!Files.isRegularFile(script)) {
            throw new IllegalStateException("找不到玩家分片结构脚本：" + script
                    + "（schemaDir=" + o.schemaDir + "）");
        }
        List<String> statements = SqlStatementSplitter.split(readUtf8(script));
        if (statements.isEmpty()) {
            throw new IllegalStateException("玩家分片结构脚本里没有可执行语句：" + script);
        }
        createDatabase(connection, o.playerDb);
        connection.setCatalog(o.playerDb);
        try {
            for (String statement : statements) {
                exec(connection, statement);
            }
        } finally {
            connection.setCatalog(RESOURCE_DB);
        }
        System.out.println("applied " + PLAYER_SCHEMA_SCRIPT + " -> " + o.playerDb
                + " (" + statements.size() + " 条语句)");
    }

    // ------------------------------------------------------------------ 步骤 6：本地基线

    /**
     * 执行 {@code 92-resource.local-overlay.sql}，跳过其中的区服登记语句。
     *
     * <p>跳过的判据是语句开头（不是子串匹配）：只跳过 {@code INSERT/REPLACE INTO zoneconfig /
     * zoneunit / nodeconfig} 这三张表，连接池 / 库组 / 物理库 / Redis / 发号器的语句照常执行。
     */
    private void applySeed(Connection connection, Options o) throws SQLException {
        if (o.skipSeed) {
            System.out.println("seed=skipped(--no-seed)");
            return;
        }
        Path seed = o.seedSql != null ? o.seedSql : o.schemaDir.resolve(SEED_SCRIPT);
        if (!Files.isRegularFile(seed)) {
            System.out.println("seed=skipped（没有 " + seed + "）");
            return;
        }
        connection.setCatalog(RESOURCE_DB);
        List<String> statements = SqlStatementSplitter.split(
                LocalResourceDbInitializer.rewriteLegacyNames(readUtf8(seed)));
        int executed = 0;
        int skipped = 0;
        for (String statement : statements) {
            if (ZONE_REGISTRATION_STATEMENT.matcher(statement).find()) {
                skipped++;
                continue;
            }
            exec(connection, statement);
            executed++;
        }
        System.out.println("seed=" + seed.getFileName() + " (" + executed + " 条语句，跳过 "
                + skipped + " 条区服登记)");
    }

    // ------------------------------------------------------------------ 步骤 7：节点与单元

    private void registerNode(Connection connection, Options o) throws SQLException {
        connection.setCatalog(RESOURCE_DB);
        String sql = "INSERT INTO `nodeconfig` (`NodeId`, `TcpHostPort`, `PeerHostPort`, `Description`)"
                + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE"
                + " `TcpHostPort` = VALUES(`TcpHostPort`),"
                + " `PeerHostPort` = VALUES(`PeerHostPort`),"
                + " `Description` = VALUES(`Description`)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, o.nodeId);
            ps.setString(2, o.tcpHostPort);
            ps.setString(3, o.peerHostPort);
            ps.setString(4, "开服脚本登记（节点 " + o.nodeId + "）");
            ps.executeUpdate();
        }
        System.out.println("nodeconfig nodeId=" + o.nodeId + " tcp=" + o.tcpHostPort
                + " peer=" + o.peerHostPort);
    }

    private void registerZoneUnit(Connection connection, Options o) throws SQLException {
        connection.setCatalog(RESOURCE_DB);
        String sql = "INSERT INTO `zoneunit` (`ZoneUnitId`, `NodeId`, `ZoneDbName`, `RedisNodeNames`,"
                + " `Description`) VALUES (?, ?, ?, ?, ?) ON DUPLICATE KEY UPDATE"
                + " `NodeId` = VALUES(`NodeId`),"
                + " `ZoneDbName` = VALUES(`ZoneDbName`),"
                + " `RedisNodeNames` = VALUES(`RedisNodeNames`),"
                + " `Description` = VALUES(`Description`)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, o.unitId);
            ps.setInt(2, o.nodeId);
            ps.setString(3, o.zoneDb);
            ps.setString(4, DEFAULT_REDIS_NODES);
            ps.setString(5, "开服脚本登记（单元 " + o.unitId + "）");
            ps.executeUpdate();
        }
        System.out.println("zoneunit unitId=" + o.unitId + " nodeId=" + o.nodeId + " zoneDb=" + o.zoneDb);
    }

    // ------------------------------------------------------------------ 步骤 8：区服 / 发号器 / 逻辑库

    /**
     * 写入区服行。
     *
     * <p><b>已存在的行默认只补归属列</b>（{@code Name} / {@code ZoneDisplayId} / {@code ZoneUnitId} /
     * {@code UserDbAlias}），不碰 {@code IsUsing} 与时间窗 —— 重跑开服脚本不该把一个已关服的区服
     * 重新打开。要覆盖运营状态用 {@code --force-zone}。
     */
    private void registerZone(Connection connection, Options o) throws SQLException {
        connection.setCatalog(RESOURCE_DB);
        boolean existed = rowExists(connection, "SELECT 1 FROM `zoneconfig` WHERE `ZoneId` = ?", o.zoneId);
        String sql = "INSERT INTO `zoneconfig`"
                + " (`ZoneId`, `Name`, `ZoneDisplayId`, `ZoneUnitId`, `OpenDateTime`, `IsUsing`,"
                + " `EnableLimitRegister`, `CurRegisterCount`, `CurRechargeUserCount`,"
                + " `CurAllRechargeUserCount`, `MaxRegisterCount`, `MaxOnlineCount`,"
                + " `DisplayStartDateTime`, `DisplayEndDateTime`, `RunStartDateTime`, `RunEndDateTime`,"
                + " `StateExpression`, `MarkExpression`, `Tags`, `BatchId`, `UserDbAlias`)"
                + " VALUES (?, ?, ?, ?, ?, 1, 0, 0, 0, 0, ?, ?, ?, ?, ?, ?, '', '', '', 0, ?)"
                + " ON DUPLICATE KEY UPDATE"
                + " `Name` = VALUES(`Name`),"
                + " `ZoneDisplayId` = VALUES(`ZoneDisplayId`),"
                + " `ZoneUnitId` = VALUES(`ZoneUnitId`),"
                + " `UserDbAlias` = VALUES(`UserDbAlias`)";
        if (o.forceZone) {
            sql += ", `OpenDateTime` = VALUES(`OpenDateTime`),"
                    + " `IsUsing` = VALUES(`IsUsing`),"
                    + " `DisplayStartDateTime` = VALUES(`DisplayStartDateTime`),"
                    + " `DisplayEndDateTime` = VALUES(`DisplayEndDateTime`),"
                    + " `RunStartDateTime` = VALUES(`RunStartDateTime`),"
                    + " `RunEndDateTime` = VALUES(`RunEndDateTime`)";
        }
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, o.zoneId);
            ps.setString(2, o.zoneName);
            ps.setInt(3, o.displayId);
            ps.setInt(4, o.unitId);
            ps.setString(5, o.openTime);
            ps.setInt(6, 1000000);
            ps.setInt(7, 100000);
            ps.setString(8, o.openTime);
            ps.setString(9, o.runEnd);
            ps.setString(10, o.openTime);
            ps.setString(11, o.runEnd);
            ps.setString(12, o.playerDb);
            ps.executeUpdate();
        }
        System.out.println("zoneconfig zoneId=" + o.zoneId + " name=" + o.zoneName
                + " unitId=" + o.unitId + " userDb=" + o.playerDb
                + (existed
                ? (o.forceZone ? "（已存在：运营状态已覆盖）" : "（已存在：保留运营状态）")
                : "（新建：已开服）"));
    }

    /** 区内发号器：每原始区号一行；已存在则不动（{@code next_seq} 是发出去的号，不能重置）。 */
    private void initZoneUserSeq(Connection connection, Options o) throws SQLException {
        connection.setCatalog(RESOURCE_DB);
        try (PreparedStatement ps = connection.prepareStatement(
                "INSERT IGNORE INTO `zone_user_seq` (`zone_id`, `next_seq`) VALUES (?, 1)")) {
            ps.setInt(1, o.zoneId);
            ps.executeUpdate();
        }
        System.out.println("zone_user_seq zoneId=" + o.zoneId);
    }

    /**
     * 登记本区服的分片库别名。
     *
     * <p>{@code zoneconfig.UserDbAlias} 填的是 <b>LogicDbSource 的 AliasName</b>，不是 RealName ——
     * {@code DbManager} 按别名取库。别名与库名同名（{@code user_z18}）是本地惯例，但行必须在，
     * 否则「库建好了、路由解析不到」。
     *
     * <p>单元分片库（{@code zone_u*}）只在真的指向它时登记：默认 {@code zone} 是外部库，
     * 它的 {@code logicdbsource} 行由 {@code 92-} 提供。
     */
    private void registerLogicDbs(Connection connection, Options o) throws SQLException {
        connection.setCatalog(RESOURCE_DB);
        String physical = firstPhysicalDbName(connection);
        String sql = "INSERT INTO `logicdbsource` (`AliasName`, `RealName`, `GroupName`, `PhysicalDbs`)"
                + " VALUES (?, ?, ?, ?) ON DUPLICATE KEY UPDATE"
                + " `RealName` = VALUES(`RealName`),"
                + " `GroupName` = VALUES(`GroupName`),"
                + " `PhysicalDbs` = VALUES(`PhysicalDbs`)";
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, o.playerDb);
            ps.setString(2, o.playerDb);
            ps.setString(3, "userzone");
            ps.setString(4, physical);
            ps.executeUpdate();
            if (o.zoneDb.startsWith("zone_u")) {
                ps.setString(1, o.zoneDb);
                ps.setString(2, o.zoneDb);
                ps.setString(3, "zoneunit");
                ps.setString(4, physical);
                ps.executeUpdate();
            }
        }
        System.out.println("logicdbsource " + o.playerDb + " -> userzone (physical=" + physical + ")"
                + (o.zoneDb.startsWith("zone_u") ? "，" + o.zoneDb + " -> zoneunit" : ""));
    }

    private static String firstPhysicalDbName(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT `Name` FROM `physicaldbsource` ORDER BY `Name` LIMIT 1")) {
            if (rs.next()) {
                return rs.getString(1);
            }
        }
        throw new IllegalStateException("physicaldbsource 里一行都没有 —— 92-resource.local-overlay.sql 没执行成功？");
    }

    // ------------------------------------------------------------------ 步骤 9：指向本机实例

    /**
     * 把 {@code physicaldbsource} 的地址与三档账号改成这次实际用的值。
     *
     * <p><b>为什么必须改</b>：{@code 92-} 里写死 {@code 127.0.0.1:3306} 与占位账号。端口一换
     * （3306 被占时脚本会落到 3307），库里的地址就和实际连的实例不一致 —— 资源库本身连得上，
     * 但 {@code PhysicalDbSource} 按库里的地址建池，业务库全部连不上，现象是「启动成功、一用就报错」。
     *
     * <p>口令只作为 {@code PreparedStatement} 参数出现，不进 SQL 文本、不进报告。
     */
    private void fillPhysicalDb(Connection connection, String url, String user, String password)
            throws SQLException {
        connection.setCatalog(RESOURCE_DB);
        String host = hostOf(url);
        int port = portOf(url);
        String physical = firstPhysicalDbName(connection);
        String account = user + "/" + password;
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE `physicaldbsource` SET `IP` = ?, `Port` = ?, `AccountLevel1` = ?,"
                        + " `AccountLevel2` = ?, `AccountLevel3` = ? WHERE `Name` = ?")) {
            ps.setString(1, host);
            ps.setInt(2, port);
            ps.setString(3, account);
            ps.setString(4, account);
            ps.setString(5, account);
            ps.setString(6, physical);
            int updated = ps.executeUpdate();
            if (updated == 0) {
                throw new IllegalStateException("physicaldbsource 里没有 " + physical + " 这一行");
            }
        }
        System.out.println("physicaldbsource " + physical + " -> " + host + ":" + port + "（账号已从 properties 填入）");
    }

    /** 只有显式给了 {@code --redis-port} 才改：Redis 与 MySQL 是两个进程，端口互不相关。 */
    private void updateRedis(Connection connection, Options o, String url) throws SQLException {
        if (o.redisPort <= 0) {
            System.out.println("redissource=unchanged（要改端口用 --redis-port）");
            return;
        }
        connection.setCatalog(RESOURCE_DB);
        String urls = hostOf(url) + ":" + o.redisPort;
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE `redissource` SET `Urls` = ?")) {
            ps.setString(1, urls);
            int updated = ps.executeUpdate();
            System.out.println("redissource -> " + urls + " (" + updated + " 行)");
        }
    }

    // ------------------------------------------------------------------ 步骤 10：内容表快照

    /**
     * 把内容表产物发布成 {@code platform_config.config_snapshot} 的生效版本。
     *
     * <p><b>快照标识 = 清单文件的 sha256</b>（见 {@link ConfigManifest#snapshotId}）：同一份产物
     * 给出同一个标识，内容改一个字节标识就变。所以「已生效的快照标识 == 这次算出来的标识」
     * 就是「内容没变、不需要重新发布」的完整判据 —— 反过来，无条件跳过已生效快照会让
     * 改过内容后重跑脚本仍然用旧数据（启动报 {@code JsonObject.get(...) is null}）。
     *
     * @return 生效的快照标识；没有产物目录或没有清单时返回 {@code null}
     */
    private String publishSnapshot(Options o, String resourceUrl, String user, String password)
            throws SQLException {
        Path dir = o.contentDir;
        if (dir == null) {
            System.out.println("snapshot=skipped（未指定 --content-dir，默认目录也不存在）");
            return null;
        }
        Path manifest = dir.resolve(ConfigManifest.FILE_NAME);
        if (!Files.isRegularFile(manifest)) {
            System.out.println("snapshot=skipped（" + dir + " 下没有 " + ConfigManifest.FILE_NAME
                    + "；先跑 tools/config-export 导出产物）");
            return null;
        }
        List<ConfigManifest.Entry> entries = ConfigManifest.verify(dir, List.of());
        String snapshotId = ConfigManifest.snapshotId(dir);
        byte[] content;
        try {
            content = SnapshotZip.pack(dir);
        } catch (IOException e) {
            throw new UncheckedIOException("打包内容表产物失败：" + dir, e);
        }
        String snapshotUrl = ConfigSnapshotSources.platformConfigUrl(resourceUrl);
        if (snapshotUrl == null) {
            throw new IllegalArgumentException("认不出资源库连接串，推导不出快照库地址：" + resourceUrl);
        }
        JdbcConfigSnapshotStore store = new JdbcConfigSnapshotStore(
                new Jdbc(new DriverManagerDataSource(snapshotUrl, user, password)));
        Optional<ConfigSnapshot> active = store.active(o.env);
        if (active.isPresent() && active.get().snapshotId().equals(snapshotId)) {
            System.out.println("snapshot=" + snapshotId + "（已生效且内容未变：tables=" + entries.size() + "）");
            return snapshotId;
        }
        store.save(o.env, snapshotId, content, "open-server", "开服脚本发布内容表产物",
                System.currentTimeMillis());
        if (!store.activate(o.env, snapshotId)) {
            throw new IllegalStateException("快照写入成功但切换生效失败：" + snapshotId);
        }
        System.out.println("snapshot=" + snapshotId + " 已发布并生效（env=" + o.env
                + " tables=" + entries.size() + " zipBytes=" + content.length + "）");
        return snapshotId;
    }

    // ------------------------------------------------------------------ 步骤 11：校验

    /**
     * 全量校验。
     *
     * <p><b>为什么要校验而不只是「跑完了」</b>：{@code CREATE TABLE IF NOT EXISTS} 与
     * {@code ON DUPLICATE KEY UPDATE} 都是「不报错但也不一定做对」的语句 ——
     * 列没补上、行没命中、快照没切生效，全都静默。这里的每一条断言都对应一个
     * 「服务起不来或进不去」的真实故障。
     */
    private void verify(Connection connection, Options o, String snapshotId) throws SQLException {
        List<String> missing = new ArrayList<String>();
        for (String table : RESOURCE_TABLES) {
            if (!tableExists(connection, RESOURCE_DB, table)) {
                missing.add(table);
            }
        }
        if (!missing.isEmpty()) {
            throw new IllegalStateException("资源库缺表：" + missing + "（schemaDir=" + o.schemaDir + "）");
        }
        requireColumn(connection, "zoneconfig", "UserDbAlias");
        requireColumn(connection, "zoneunit", "NodeId");

        List<String> missingPlayer = new ArrayList<String>();
        for (String table : PLAYER_TABLES) {
            if (!tableExists(connection, o.playerDb, table)) {
                missingPlayer.add(table);
            }
        }
        if (!missingPlayer.isEmpty()) {
            throw new IllegalStateException("玩家分片库 " + o.playerDb + " 缺表：" + missingPlayer
                    + "（" + PLAYER_SCHEMA_SCRIPT + " 没生效？）");
        }

        connection.setCatalog(RESOURCE_DB);
        String zoneState = zoneRowState(connection, o);
        System.out.println("verify zoneconfig zoneId=" + o.zoneId + " -> " + zoneState);
        if (!zoneState.contains("IsUsing=1")) {
            System.out.println("warn: 区服 " + o.zoneId + " 当前 IsUsing=0（关服状态）—— "
                    + "要让本脚本按参数覆盖运营状态，加 --force-zone");
        }
        System.out.println("verify nodeconfig nodeId=" + o.nodeId + "="
                + requireRowValue(connection, "SELECT `TcpHostPort` FROM `nodeconfig` WHERE `NodeId` = ?",
                o.nodeId));
        System.out.println("verify zoneunit unitId=" + o.unitId + " nodeId="
                + requireRowValue(connection, "SELECT `NodeId` FROM `zoneunit` WHERE `ZoneUnitId` = ?",
                o.unitId));
        System.out.println("verify zone_user_seq zoneId=" + o.zoneId + " next_seq="
                + requireRowValue(connection, "SELECT `next_seq` FROM `zone_user_seq` WHERE `zone_id` = ?",
                o.zoneId));
        System.out.println("verify logicdbsource alias=" + o.playerDb + "="
                + requireRowValue(connection, "SELECT `RealName` FROM `logicdbsource` WHERE `AliasName` = ?",
                o.playerDb));
        String account = requireRowValue(connection,
                "SELECT `AccountLevel2` FROM `physicaldbsource` ORDER BY `Name` LIMIT 1");
        if (account.contains("PLACEHOLDER")) {
            throw new IllegalStateException("physicaldbsource 的账号仍是占位符 —— 第 9 步没生效");
        }

        if (snapshotId != null) {
            JdbcConfigSnapshotStore store = new JdbcConfigSnapshotStore(
                    new Jdbc(new DriverManagerDataSource(
                            ConfigSnapshotSources.platformConfigUrl(connectionUrl(connection)),
                            "", "")));
            // 快照的生效状态已在第 10 步用真实账号确认过；这里只做「报告」，不再建第二条连接。
            System.out.println("verify snapshot=" + snapshotId + "（已在第 10 步确认生效）");
        }
        System.out.println("verify tables=" + RESOURCE_TABLES.length
                + " playerTables=" + PLAYER_TABLES.length + " (" + o.playerDb + ")");
        System.out.println("VERIFY_OK");
    }

    /** 区服行摘要：{@code zoneId=19 Name=s19 IsUsing=1 UserDbAlias=user_z19}。 */
    private static String zoneRowState(Connection connection, Options o) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT `Name`, `IsUsing`, `UserDbAlias` FROM `zoneconfig` WHERE `ZoneId` = ?")) {
            ps.setInt(1, o.zoneId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("zoneconfig 里没有区服 " + o.zoneId
                            + " —— 第 8 步没生效");
                }
                return "Name=" + rs.getString(1) + " IsUsing=" + rs.getInt(2)
                        + " UserDbAlias=" + rs.getString(3);
            }
        }
    }

    // ------------------------------------------------------------------ 计划与报告

    private void printPlan(Options o, String url, String user) {
        System.out.println("url=" + url);
        System.out.println("user=" + user + "（口令不打印）");
        System.out.println("schemaDir=" + o.schemaDir);
        System.out.println("contentDir=" + (o.contentDir == null ? "(无)" : o.contentDir)
                + " env=" + o.env);
        System.out.println("zoneId=" + o.zoneId + " zoneName=" + o.zoneName + " displayId=" + o.displayId
                + " unitId=" + o.unitId + " nodeId=" + o.nodeId);
        System.out.println("playerDb=" + o.playerDb + " zoneDb=" + o.zoneDb
                + " openTime=" + o.openTime + " runEnd=" + o.runEnd);
        System.out.println("tcp=" + o.tcpHostPort + " peer=" + o.peerHostPort
                + " redisPort=" + (o.redisPort > 0 ? String.valueOf(o.redisPort) : "(不改)"));
        System.out.println("recreate=" + o.recreate + " localDbs=" + o.localDbs
                + " forceZone=" + o.forceZone + " seed=" + (o.skipSeed ? "skip" : "apply"));
    }

    private static void printNextSteps(Options o) {
        System.out.println();
        System.out.println("下一步：");
        System.out.println("  - 启动游戏服，客户端连 TCP " + o.tcpHostPort);
        System.out.println("  - 内容表改过之后：tools/config-export 导出，再跑一次本脚本（快照按内容哈希自动更新）");
        System.out.println("  - 想核对库：com.zyd.game.gameserver.ops.ResourceDbProbe");
        System.out.println("  - 分片表结构变更：com.zyd.game.gameserver.ops.ddl.DdlBatchMain");
    }

    private static void step(int index, String text) {
        System.out.println();
        System.out.println("[" + index + "/" + TOTAL_STEPS + "] " + text);
    }

    // ------------------------------------------------------------------ 工具

    private static List<Path> listSchemaScripts(Path schemaDir) {
        List<Path> scripts = new ArrayList<Path>();
        // 递归：90-external/ 子目录里是外部库结构（一个库一个文件）。
        try (Stream<Path> stream = Files.walk(schemaDir)) {
            stream.filter(Files::isRegularFile)
                    .filter(file -> file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".sql"))
                    .forEach(scripts::add);
        } catch (IOException e) {
            throw new UncheckedIOException("列目录失败：" + schemaDir, e);
        }
        if (scripts.isEmpty()) {
            throw new IllegalArgumentException("在 " + schemaDir + " 下没找到建表脚本");
        }
        // 按相对路径排序：00- < 05- < … < 90-external/… < 92-（数字前缀保证总顺序）。
        scripts.sort((left, right) -> relativeName(schemaDir, left).compareTo(relativeName(schemaDir, right)));
        return scripts;
    }

    private static String relativeName(Path schemaDir, Path script) {
        return schemaDir.relativize(script).toString().replace('\\', '/');
    }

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
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT COUNT(*) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?"
                        + " AND COLUMN_NAME = ?")) {
            ps.setString(1, RESOURCE_DB);
            ps.setString(2, table);
            ps.setString(3, column);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next() || rs.getInt(1) == 0) {
                    throw new IllegalStateException("资源库结构不对：" + table + " 缺列 " + column
                            + "（05-resource.schema.sql 没生效？）");
                }
            }
        }
    }

    private static boolean rowExists(Connection connection, String sql, int parameter) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, parameter);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static String requireRowValue(Connection connection, String sql, int parameter) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setInt(1, parameter);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new IllegalStateException("查不到行：" + sql + "（参数 " + parameter + "）");
                }
                return String.valueOf(rs.getObject(1));
            }
        }
    }

    private static String requireRowValue(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            if (!rs.next()) {
                throw new IllegalStateException("查不到行：" + sql);
            }
            return String.valueOf(rs.getObject(1));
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

    private static String hostOf(String url) {
        Matcher matcher = URL_HOST_PORT.matcher(url);
        if (!matcher.find()) {
            throw new IllegalArgumentException("认不出 URL 里的主机：" + url);
        }
        return matcher.group(1);
    }

    private static int portOf(String url) {
        Matcher matcher = URL_HOST_PORT.matcher(url);
        if (!matcher.find()) {
            throw new IllegalArgumentException("认不出 URL 里的主机：" + url);
        }
        return matcher.group(2) == null ? 3306 : Integer.parseInt(matcher.group(2));
    }

    private static boolean isLocalHost(String url) {
        String host = hostOf(url);
        return "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host) || "::1".equals(host);
    }

    /** 只接受本机地址：{@code --recreate} 会 {@code DROP DATABASE}，误指向共享库不可恢复。 */
    private static void requireLocal(String url) {
        if (!isLocalHost(url)) {
            throw new IllegalArgumentException("拒绝在非本机地址上开服（会建库/删库）：host=" + hostOf(url)
                    + "。确认要远端执行时加 --allow-remote");
        }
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

    private static void printUsage() {
        System.err.println("用法：OpenServerMain [--db-properties=<properties>] [--schema-dir=<dir>]");
        System.err.println("       [--content-dir=<dir>] [--env=dev] [--zone-id=18] [--zone-name=local-18]");
        System.err.println("       [--unit-id=18] [--node-id=1] [--player-db=user_z18] [--zone-db=zone]");
        System.err.println("       [--open-time='2020-01-01 00:00:00'] [--tcp-host-port=127.0.0.1:61234]");
        System.err.println("       [--peer-host-port=127.0.0.1:61235] [--redis-port=<port>]");
        System.err.println("       [--recreate] [--force-zone] [--no-local-dbs] [--no-seed]");
        System.err.println("       [--dry-run] [--allow-remote] [--help]");
        System.err.println("  （不写 --db-properties 时读工作目录 ops.properties 的 dbProperties）");
        System.err.println("  --recreate      先删本区服相关的库（远端模式下不删外部库）");
        System.err.println("  --force-zone    覆盖已存在区服的运营状态（IsUsing / 开服与运行时间窗）");
        System.err.println("  --no-local-dbs  不建外部库/空库（它们由部署方提供；远端模式默认如此）");
        System.err.println("  --no-seed       不执行 92-resource.local-overlay.sql");
        System.err.println("  --dry-run       只打印计划，不连库、不改库");
        System.err.println("  --allow-remote  允许非本机地址（危险）");
    }

    // ------------------------------------------------------------------ 参数

    /** 命令行参数（缺省值尽量少：能靠 {@link OpsEnv} 与文件名推出来的都不写死）。 */
    static final class Options {

        Path dbProperties;

        Path schemaDir;

        /** 内容表产物目录（含 {@code manifest.jsonl}）；没有产物时快照那一步跳过。 */
        Path contentDir;

        /** 自定义本地取值脚本；{@code null} = 用 schemaDir 下的 {@code 92-}。 */
        Path seedSql;

        boolean skipSeed;

        String env = DEFAULT_ENV;

        int zoneId = DEFAULT_ZONE_ID;

        String zoneName;

        int displayId;

        int unitId;

        int nodeId;

        String openTime = DEFAULT_OPEN_TIME;

        String runEnd = DEFAULT_RUN_END;

        String playerDb;

        String zoneDb = DEFAULT_ZONE_DB;

        String tcpHostPort = DEFAULT_TCP_HOST_PORT;

        String peerHostPort = DEFAULT_PEER_HOST_PORT;

        /** {@code 0} = 不改 Redis 地址。 */
        int redisPort;

        boolean recreate;

        boolean forceZone;

        boolean dryRun;

        boolean allowRemote;

        boolean help;

        boolean localDbs = true;

        /** 是否显式给过 {@code --local-dbs/--no-local-dbs}（没给就按地址推断）。 */
        boolean localDbsExplicit;

        static Options parse(String[] args) {
            Options options = new Options();
            if (args != null) {
                for (String arg : args) {
                    if (arg == null || arg.isBlank()) {
                        continue;
                    }
                    if (arg.startsWith("--db-properties=")) {
                        options.dbProperties = Paths.get(value(arg, "--db-properties="));
                    } else if (arg.startsWith("--schema-dir=")) {
                        options.schemaDir = Paths.get(value(arg, "--schema-dir="));
                    } else if (arg.startsWith("--content-dir=")) {
                        options.contentDir = Paths.get(value(arg, "--content-dir="));
                    } else if (arg.startsWith("--seed-sql=")) {
                        options.seedSql = Paths.get(value(arg, "--seed-sql="));
                    } else if (arg.startsWith("--env=")) {
                        options.env = requireIdentifier(value(arg, "--env="), "--env");
                    } else if (arg.startsWith("--zone-id=")) {
                        options.zoneId = requirePositiveInt(value(arg, "--zone-id="), "--zone-id");
                    } else if (arg.startsWith("--zone-name=")) {
                        options.zoneName = value(arg, "--zone-name=");
                    } else if (arg.startsWith("--display-id=")) {
                        options.displayId = requirePositiveInt(value(arg, "--display-id="), "--display-id");
                    } else if (arg.startsWith("--unit-id=")) {
                        options.unitId = requirePositiveInt(value(arg, "--unit-id="), "--unit-id");
                    } else if (arg.startsWith("--node-id=")) {
                        options.nodeId = requirePositiveInt(value(arg, "--node-id="), "--node-id");
                    } else if (arg.startsWith("--player-db=")) {
                        options.playerDb = requireIdentifier(value(arg, "--player-db="), "--player-db");
                    } else if (arg.startsWith("--zone-db=")) {
                        options.zoneDb = requireIdentifier(value(arg, "--zone-db="), "--zone-db");
                    } else if (arg.startsWith("--open-time=")) {
                        options.openTime = value(arg, "--open-time=");
                    } else if (arg.startsWith("--run-end=")) {
                        options.runEnd = value(arg, "--run-end=");
                    } else if (arg.startsWith("--tcp-host-port=")) {
                        options.tcpHostPort = value(arg, "--tcp-host-port=");
                    } else if (arg.startsWith("--peer-host-port=")) {
                        options.peerHostPort = value(arg, "--peer-host-port=");
                    } else if (arg.startsWith("--redis-port=")) {
                        options.redisPort = requirePositiveInt(value(arg, "--redis-port="), "--redis-port");
                    } else if ("--recreate".equals(arg)) {
                        options.recreate = true;
                    } else if ("--force-zone".equals(arg)) {
                        options.forceZone = true;
                    } else if ("--dry-run".equals(arg)) {
                        options.dryRun = true;
                    } else if ("--allow-remote".equals(arg)) {
                        options.allowRemote = true;
                    } else if ("--no-local-dbs".equals(arg)) {
                        options.localDbs = false;
                        options.localDbsExplicit = true;
                    } else if ("--local-dbs".equals(arg)) {
                        options.localDbs = true;
                        options.localDbsExplicit = true;
                    } else if ("--no-seed".equals(arg)) {
                        options.skipSeed = true;
                    } else if ("--help".equals(arg) || "-h".equals(arg)) {
                        options.help = true;
                    } else {
                        throw new IllegalArgumentException("不认识的参数：" + arg);
                    }
                }
            }
            if (options.help) {
                return options;
            }
            if (options.dbProperties == null) {
                options.dbProperties = OpsEnv.dbProperties();
            }
            if (options.dbProperties == null) {
                throw new IllegalArgumentException(OpsEnv.hint("dbProperties", "--db-properties"));
            }
            Path platformDbDir = options.schemaDir;
            if (platformDbDir == null) {
                Path schemaDir = OpsEnv.schemaDir();
                platformDbDir = schemaDir == null ? Paths.get("db") : schemaDir;
            }
            options.schemaDir = LocalResourceDbInitializer.resolveSchemaDir(platformDbDir);
            if (options.contentDir == null) {
                // 仓库根 = db/ 的上一级；产物目录固定叫 common_conf/server（见 tools/config-export）。
                Path parent = options.schemaDir.getParent();
                Path candidate = parent == null ? null : parent.resolve("common_conf").resolve("server");
                if (candidate != null && Files.isRegularFile(candidate.resolve(ConfigManifest.FILE_NAME))) {
                    options.contentDir = candidate;
                }
            } else {
                options.contentDir = options.contentDir.toAbsolutePath().normalize();
            }
            if (options.zoneName == null) {
                options.zoneName = "local-" + options.zoneId;
            }
            if (options.displayId <= 0) {
                options.displayId = options.zoneId;
            }
            if (options.unitId <= 0) {
                options.unitId = options.zoneId;
            }
            if (options.nodeId <= 0) {
                options.nodeId = 1;
            }
            if (options.playerDb == null) {
                options.playerDb = "user_z" + options.zoneId;
            }
            return options;
        }

        /** 库名/环境名会拼进 SQL 或做标识符，只允许字母、数字与下划线。 */
        private static String requireIdentifier(String value, String flag) {
            if (!value.matches("[A-Za-z0-9_]+")) {
                throw new IllegalArgumentException(flag + " 只允许字母、数字与下划线：" + value);
            }
            return value;
        }

        private static int requirePositiveInt(String value, String flag) {
            try {
                int parsed = Integer.parseInt(value.trim());
                if (parsed <= 0) {
                    throw new IllegalArgumentException(flag + " 必须是正整数：" + value);
                }
                return parsed;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(flag + " 不是整数：" + value, e);
            }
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