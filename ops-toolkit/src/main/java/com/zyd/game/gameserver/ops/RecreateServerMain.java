package com.zyd.game.gameserver.ops;

import com.zyd.game.gameserver.config.tables.ConfigSnapshotSources;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;

/**
 * <b>删档重建</b>：删除指定范围的库与区服登记行，然后（默认）调用
 * {@link OpenServerMain#run(OpenServerMain.Options)} 把实例重新初始化到可开服状态。
 *
 * <h2>为什么必须与 {@link OpenServerMain} 分开</h2>
 * 「补全空/半满实例」与「删掉玩家数据重来」是两种风险完全不同的操作。后者一旦误执行，
 * 没有任何幂等手段可以恢复。因此本类不提供 {@code --force}、不接受直接传库名，也没有
 * 「先跑一次看看，顺便把库删了」的模式：
 * <ul>
 *   <li>{@code --scope=zone|player|all} <b>必填</b>，删除清单只来自固定白名单和区服参数派生；</li>
 *   <li>执行前打印完整计划与令牌；没有 {@code --confirm=<token>} 或令牌不逐字相同，
 *       只打印计划并以退出码 {@code 2} 结束，<b>不连接数据库、不执行任何 SQL</b>；</li>
 *   <li>{@code --dry-run} 只打印计划与令牌，退出码 {@code 0}；</li>
 *   <li>默认只允许本机实例，远端必须显式 {@code --allow-remote}。</li>
 * </ul>
 *
 * <h2>scope 的准确范围</h2>
 * <ul>
 *   <li>{@code zone}：{@code resource}、{@code platform_warzone}、{@code platform_config}、
 *       {@code platform_gm}；计划同时列出本区服的 {@code zoneconfig} / {@code zone_user_seq} /
 *       {@code logicdbsource} 登记行。由于 {@code resource} 本身会被删除，这些行随库一起消失；</li>
 *   <li>{@code player}：只删 {@code playerDb}，并删除本区服的 {@code zoneconfig} /
 *       {@code zone_user_seq} 行（{@code logicdbsource} 别名保留，重建时会幂等更新）；</li>
 *   <li>{@code all}：{@code zone} + {@code player} + {@link OpenServerMain#LOCAL_EXTERNAL_DBS} +
 *       {@link OpenServerMain#LOCAL_EMPTY_DBS} + 本区服的 {@code zone_u<unitId>}。</li>
 * </ul>
 *
 * <p>库是否存在在令牌校验<b>之后</b>才查询；不存在的库打印 {@code absent} 并继续，
 * 因此重复执行不会因为「上一次已经删过」而失败。
 *
 * <h2>执行顺序</h2>
 * <pre>
 *   1. 计划与令牌（不连库）
 *   2. 逐字校验 confirm
 *   3. 把本区服 zoneconfig.IsUsing 置 0，先掐入口
 *   4. 按计划 DROP DATABASE（逐个打印 present / absent）
 *   5. 删除仍存在的 resource 里的区服行（resource 已随 zone 删除时打印 skipped）
 *   6. 默认调用 OpenServerMain 的 10 步初始化；--no-reinit 时只删
 *   7. 输出 RECREATE_OK
 * </pre>
 *
 * <p>重建前若 {@code resource} 已被删除，会先建一个空库作为 JDBC 连接锚点：
 * {@link OpenServerMain} 的连接串指向 {@code resource}，而 MySQL/MariaDB 不允许连接一个
 * 尚不存在的默认库。其余库仍由 {@code 00-server.create-databases.sql} 创建。
 *
 * <p>退出码：{@code 0} 成功（或 dry-run）；{@code 2} 参数错误、缺少/错误令牌；
 * {@code 1} 执行失败。口令只从 properties 读取，只作为 JDBC 连接参数，不进入 SQL 文本或报告。
 */
public final class RecreateServerMain {

    /**
     * 本工具拥有的区服级/平台级库。顺序与 {@code 00-server.create-databases.sql} 保持一致。
     */
    static final List<String> ZONE_DATABASES = List.of(
            OpenServerMain.RESOURCE_DB,
            "platform_warzone",
            ConfigSnapshotSources.SNAPSHOT_DATABASE_NAME,
            "platform_gm");

    private static final List<String> SYSTEM_DATABASES = List.of(
            "mysql", "information_schema", "performance_schema", "sys");

    private static final int TOTAL_STEPS = 7;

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
        if (options.init.help) {
            printUsage();
            return;
        }
        try {
            int exitCode = new RecreateServerMain().run(options);
            if (exitCode != 0) {
                System.exit(exitCode);
            }
        } catch (IllegalArgumentException e) {
            System.err.println("参数/配置错误：" + e.getMessage());
            System.exit(2);
        } catch (Throwable t) {
            System.err.println("删档重建失败：" + t);
            t.printStackTrace();
            System.exit(1);
        }
    }

    int run(Options o) throws Exception {
        Properties properties = OpenServerMain.loadProperties(o.init.dbProperties);
        String url = OpenServerMain.require(properties, "url", o.init.dbProperties);
        String user = OpenServerMain.require(properties, "user", o.init.dbProperties);
        String password = properties.getProperty("password", "");
        String driver = properties.getProperty("driver", "").trim();
        if (!o.init.allowRemote) {
            OpenServerMain.requireLocal(url);
        }
        // 与 OpenServerMain.run 同一规则：本机默认建外部库，远端默认由部署方提供。
        o.init.localDbs = o.init.localDbsExplicit
                ? o.init.localDbs
                : OpenServerMain.isLocalHost(url);

        Plan plan = buildPlan(o);
        step(1, "计划与令牌（尚未连接数据库）");
        printPlan(o, url, user, plan);

        if (o.init.dryRun) {
            System.out.println("RECREATE_DRY_RUN scope=" + o.scope.id + " databases=" + plan.databases.size()
                    + "（没有连接数据库、没有执行 SQL）");
            return 0;
        }

        step(2, "令牌校验");
        if (o.confirm == null) {
            return rejectWithoutSql("缺少 --confirm；只打印计划，未连接数据库、未执行 SQL", plan);
        }
        if (!plan.token.equals(o.confirm)) {
            return rejectWithoutSql("--confirm 与本次计划不一致（必须逐字复制，区分大小写）；"
                    + "只打印计划，未连接数据库、未执行 SQL", plan);
        }
        System.out.println("confirm=accepted（与本次计划逐字相同）");
        validateReinitOptions(o);

        if (!driver.isEmpty()) {
            try {
                Class.forName(driver);
            } catch (ClassNotFoundException e) {
                throw new IllegalArgumentException("驱动类不在 classpath：" + driver
                        + "（驱动不进本模块依赖，由部署方提供）", e);
            }
        }

        try (Connection connection = DriverManager.getConnection(
                informationSchemaUrl(url), user, password)) {
            step(3, "先掐入口：置 IsUsing=0");
            disableZone(connection, o);

            step(4, "按白名单删除数据库");
            for (String database : plan.databases) {
                if (!schemaExists(connection, database)) {
                    System.out.println("drop database `" + database + "` -> absent（跳过）");
                    continue;
                }
                OpenServerMain.exec(connection, "DROP DATABASE `" + database + "`");
                System.out.println("dropped database `" + database + "`");
            }

            step(5, "删除区服登记行");
            deleteRows(connection, plan.rows);

            if (!o.noReinit) {
                step(6, "调用 OpenServerMain 重建并校验（10 步）");
                if (!schemaExists(connection, OpenServerMain.RESOURCE_DB)) {
                    // OpenServerMain 的原始 URL 默认库是 resource；库不存在时连接会在握手阶段失败。
                    OpenServerMain.createDatabase(connection, OpenServerMain.RESOURCE_DB);
                    System.out.println("created empty `" + OpenServerMain.RESOURCE_DB
                            + "` as JDBC bootstrap anchor");
                }
                if (o.scope == Scope.ALL) {
                    // 该库在计划里被删除；在重建前恢复，避免 OPEN_OK 之后才补建失败。
                    OpenServerMain.createDatabase(connection, o.unitDatabase());
                    System.out.println("created reserved unit database `" + o.unitDatabase()
                            + "`（空库；表仍按实际需求由 DdlBatchMain 下发）");
                }
                new OpenServerMain().run(o.init);
            } else {
                step(6, "重建已跳过（--no-reinit）");
                System.out.println("reinit=skipped（只删不建；后续需手动运行 OpenServerMain）");
            }
        }

        step(7, "结果");
        System.out.println("RECREATE_OK scope=" + o.scope.id + " zoneId=" + o.init.zoneId
                + " playerDb=" + o.init.playerDb + " reinit=" + (!o.noReinit));
        return 0;
    }

    // ------------------------------------------------------------------ 计划与令牌

    private static void validateReinitOptions(Options o) {
        if (o.noReinit) {
            return;
        }
        if (o.scope == Scope.ALL && !o.init.localDbs) {
            throw new IllegalArgumentException("--scope=all 会删除本地外部库/空库，但本次重建配置为"
                    + " --no-local-dbs（远端模式也默认不建）；两者同时使用会导致删后不重建。"
                    + "确实要这样删请加 --no-reinit，要重建请加 --local-dbs");
        }
        if (o.scope != Scope.PLAYER && o.init.skipSeed) {
            throw new IllegalArgumentException("--scope=" + o.scope.id + " 会删除 resource，"
                    + "随后的重建不能使用 --no-seed（缺少 physicaldbsource 等基线，必然在中途失败）。"
                    + "请去掉 --no-seed；只删不建时加 --no-reinit");
        }
    }

    private static Plan buildPlan(Options o) {
        o.validateTargets();
        LinkedHashSet<String> databases = new LinkedHashSet<String>();
        if (o.scope == Scope.ZONE || o.scope == Scope.ALL) {
            databases.addAll(ZONE_DATABASES);
        }
        if (o.scope == Scope.PLAYER || o.scope == Scope.ALL) {
            databases.add(o.init.playerDb);
        }
        if (o.scope == Scope.ALL) {
            databases.addAll(OpenServerMain.LOCAL_EXTERNAL_DBS);
            databases.addAll(OpenServerMain.LOCAL_EMPTY_DBS);
            databases.add(o.unitDatabase());
        }

        List<RowTarget> rows = new ArrayList<RowTarget>();
        rows.add(RowTarget.zoneConfig(o.init.zoneId));
        rows.add(RowTarget.zoneUserSeq(o.init.zoneId));
        if (o.scope != Scope.PLAYER) {
            rows.add(RowTarget.logicDbSource(o.init.playerDb));
        }

        for (String database : databases) {
            assertSafeDatabaseName(database);
        }
        String rowSummary = RowTarget.tokenSummary(rows);
        String token = "recreate:" + o.scope.id + ":zone=" + o.init.zoneId
                + ":dbs=" + String.join(",", databases)
                + ":rows=" + rowSummary;
        return new Plan(List.copyOf(databases), rows, token);
    }

    private static void printPlan(Options o, String url, String user, Plan plan) {
        System.out.println("url=" + url);
        System.out.println("user=" + user + "（口令不打印）");
        System.out.println("scope=" + o.scope.id + " zoneId=" + o.init.zoneId
                + " unitId=" + o.init.unitId + " nodeId=" + o.init.nodeId);
        System.out.println("playerDb=" + o.init.playerDb + " zoneDb=" + o.init.zoneDb);
        System.out.println("mode=recreate（破坏性：DROP DATABASE / DELETE）"
                + " allowRemote=" + o.init.allowRemote + " noReinit=" + o.noReinit);
        System.out.println("databases=" + plan.databases.size() + " " + plan.databases);
        for (RowTarget row : plan.rows) {
            System.out.println("row=" + row.describe());
        }
        System.out.println("reinit=" + (!o.noReinit)
                + (o.noReinit ? "" : "（随后执行 OpenServerMain 全量初始化与校验）"));
        System.out.println("confirm=" + plan.token);
        System.out.println("请逐字复制上面的令牌到 --confirm=<token>；令牌与当前 scope/参数/清单绑定。");
    }

    private static int rejectWithoutSql(String reason, Plan plan) {
        System.out.println("confirm=rejected reason=" + reason);
        System.out.println("expectedConfirm=" + plan.token);
        System.out.println("没有执行任何 SQL；退出码 2。");
        return 2;
    }

    private static void step(int index, String text) {
        System.out.println();
        System.out.println("[" + index + "/" + TOTAL_STEPS + "] " + text);
    }

    private static void printUsage() {
        System.err.println("用法：RecreateServerMain --scope=zone|player|all --confirm=<token>");
        System.err.println("       [--db-properties=<properties>] [--zone-id=18] [--player-db=user_z18]");
        System.err.println("       [--unit-id=18] [--node-id=1] [--zone-db=zone] [--no-reinit]");
        System.err.println("       [--dry-run] [--allow-remote] [--force-zone] [--no-local-dbs|--local-dbs]");
        System.err.println("       [--schema-dir=<dir>] [--content-dir=<dir>] [--no-seed] [--no-snapshot]");
        System.err.println("  --scope=zone    删 resource / platform_warzone / platform_config / platform_gm");
        System.err.println("  --scope=player  只删 playerDb + zoneconfig / zone_user_seq 里的本区服行");
        System.err.println("  --scope=all     zone + player + 本地外部库/空库 + zone_u<unitId>");
        System.err.println("  --confirm       必须与计划打印的令牌逐字相同；不给或不匹配只打印计划并退出 2");
        System.err.println("  --dry-run       只打印计划与令牌，退出 0，不连库");
        System.err.println("  --no-reinit     只删，不调用 OpenServerMain");
        System.err.println("  --allow-remote  允许非本机实例（极其危险）");
    }

    // ------------------------------------------------------------------ 数据库操作

    private static boolean schemaExists(Connection connection, String database) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?")) {
            ps.setString(1, database);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static boolean tableExists(Connection connection, String database, String table)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT 1 FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?")) {
            ps.setString(1, database);
            ps.setString(2, table);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void disableZone(Connection connection, Options o) throws SQLException {
        if (!schemaExists(connection, OpenServerMain.RESOURCE_DB)) {
            System.out.println("zoneconfig=absent（resource 不存在，跳过 IsUsing 更新）");
            return;
        }
        if (!tableExists(connection, OpenServerMain.RESOURCE_DB, "zoneconfig")) {
            System.out.println("zoneconfig=absent（表不存在，跳过 IsUsing 更新）");
            return;
        }
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE `resource`.`zoneconfig` SET `IsUsing` = 0 WHERE `ZoneId` = ?")) {
            ps.setInt(1, o.init.zoneId);
            int updated = ps.executeUpdate();
            System.out.println("zoneconfig IsUsing=0 zoneId=" + o.init.zoneId + " (" + updated + " 行)");
        }
    }

    private static void deleteRows(Connection connection, List<RowTarget> rows) throws SQLException {
        if (!schemaExists(connection, OpenServerMain.RESOURCE_DB)) {
            System.out.println("rows=skipped（resource 已删除，区服登记行随库消失）");
            return;
        }
        for (RowTarget row : rows) {
            if (!tableExists(connection, OpenServerMain.RESOURCE_DB, row.table)) {
                System.out.println("delete " + row.describe() + " -> absent（表不存在，跳过）");
                continue;
            }
            try (PreparedStatement ps = connection.prepareStatement(row.deleteSql())) {
                row.bind(ps);
                int deleted = ps.executeUpdate();
                System.out.println("delete " + row.describe() + " -> " + deleted + " 行");
            }
        }
    }

    /**
     * 把资源库 URL 的默认库换成 {@code information_schema}：即使 {@code resource} 已被删除，
     * 管理连接仍然可用；元数据查询也不依赖当前 catalog。
     */
    static String informationSchemaUrl(String url) {
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) {
            throw new IllegalArgumentException("认不出 JDBC URL：" + url);
        }
        int authorityStart = schemeEnd + 3;
        int pathStart = url.indexOf('/', authorityStart);
        if (pathStart < 0) {
            throw new IllegalArgumentException("JDBC URL 没有库名路径，无法构造管理连接：" + url);
        }
        int end = url.length();
        int query = url.indexOf('?', pathStart);
        if (query >= 0) {
            end = Math.min(end, query);
        }
        int semicolon = url.indexOf(';', pathStart);
        if (semicolon >= 0) {
            end = Math.min(end, semicolon);
        }
        return url.substring(0, pathStart + 1) + "information_schema" + url.substring(end);
    }

    private static void assertSafeDatabaseName(String name) {
        if (name == null || !name.matches("[A-Za-z0-9_]+")) {
            throw new IllegalArgumentException("拒绝非法库名（只允许字母、数字、下划线）：" + name);
        }
    }

    // ------------------------------------------------------------------ 参数与行目标

    enum Scope {
        ZONE("zone"), PLAYER("player"), ALL("all");

        final String id;

        Scope(String id) {
            this.id = id;
        }

        static Scope parse(String value) {
            for (Scope scope : values()) {
                if (scope.id.equals(value)) {
                    return scope;
                }
            }
            throw new IllegalArgumentException("--scope 只允许 zone / player / all：" + value);
        }
    }

    static final class Options {

        final OpenServerMain.Options init;
        final Scope scope;
        final String confirm;
        final boolean noReinit;

        Options(OpenServerMain.Options init, Scope scope, String confirm, boolean noReinit) {
            this.init = init;
            this.scope = scope;
            this.confirm = confirm;
            this.noReinit = noReinit;
        }

        static Options parse(String[] args) {
            List<String> baseArgs = new ArrayList<String>();
            Scope scope = null;
            String confirm = null;
            boolean noReinit = false;
            if (args != null) {
                for (String arg : args) {
                    if (arg == null || arg.isBlank()) {
                        continue;
                    }
                    if (arg.startsWith("--scope=")) {
                        if (scope != null) {
                            throw new IllegalArgumentException("--scope 只能给一次");
                        }
                        scope = Scope.parse(substringValue(arg, "--scope=").trim());
                    } else if (arg.startsWith("--confirm=")) {
                        if (confirm != null) {
                            throw new IllegalArgumentException("--confirm 只能给一次");
                        }
                        // 故意不 trim：令牌要求逐字相同，复制时多一个空格也必须被拒绝。
                        confirm = arg.substring("--confirm=".length());
                    } else if ("--no-reinit".equals(arg)) {
                        noReinit = true;
                    } else {
                        // dry-run / allow-remote / zone-id / db-properties 等继续复用 OpenServerMain 的解析。
                        baseArgs.add(arg);
                    }
                }
            }
            OpenServerMain.Options init = OpenServerMain.Options.parse(
                    baseArgs.toArray(new String[0]));
            if (init.help) {
                return new Options(init, scope, confirm, noReinit);
            }
            if (scope == null) {
                throw new IllegalArgumentException("缺少必填参数 --scope=zone|player|all（没有默认删除范围）");
            }
            return new Options(init, scope, confirm, noReinit);
        }

        String unitDatabase() {
            // 删除目标只允许由 unitId 派生；--zone-db 是重建参数，不能借它把任意库名
            // 加进 DROP 清单。默认 zoneDb=zone 是外部共享库，已由 LOCAL_EXTERNAL_DBS 覆盖。
            return "zone_u" + init.unitId;
        }

        void validateTargets() {
            Set<String> reserved = new LinkedHashSet<String>();
            reserved.addAll(ZONE_DATABASES);
            reserved.addAll(OpenServerMain.LOCAL_EXTERNAL_DBS);
            reserved.addAll(OpenServerMain.LOCAL_EMPTY_DBS);
            reserved.addAll(SYSTEM_DATABASES);
            for (String name : reserved) {
                if (name.equalsIgnoreCase(init.playerDb)) {
                    throw new IllegalArgumentException("--player-db 不能指向平台/外部/系统库："
                            + init.playerDb + "（scope=" + scope.id + "）");
                }
            }
            if (init.playerDb.equalsIgnoreCase(unitDatabase())) {
                throw new IllegalArgumentException("playerDb 与单元分片库相同，拒绝扩大删除范围："
                        + init.playerDb);
            }
        }

        private static String substringValue(String arg, String prefix) {
            String value = arg.substring(prefix.length());
            if (value.isEmpty()) {
                throw new IllegalArgumentException(prefix + " 的值不能为空");
            }
            return value;
        }
    }

    private static final class Plan {

        final List<String> databases;
        final List<RowTarget> rows;
        final String token;

        Plan(List<String> databases, List<RowTarget> rows, String token) {
            this.databases = databases;
            this.rows = rows;
            this.token = token;
        }
    }

    /**
     * 一行待删除的登记。表名/列名来自下面的固定工厂，值只能通过 PreparedStatement 绑定。
     */
    private static final class RowTarget {

        final String table;
        final String column;
        final Integer zoneId;
        final String alias;

        private RowTarget(String table, String column, Integer zoneId, String alias) {
            this.table = table;
            this.column = column;
            this.zoneId = zoneId;
            this.alias = alias;
        }

        static RowTarget zoneConfig(int zoneId) {
            return new RowTarget("zoneconfig", "ZoneId", zoneId, null);
        }

        static RowTarget zoneUserSeq(int zoneId) {
            return new RowTarget("zone_user_seq", "zone_id", zoneId, null);
        }

        static RowTarget logicDbSource(String alias) {
            return new RowTarget("logicdbsource", "AliasName", null, alias);
        }

        String describe() {
            return table + "." + column + "=" + (zoneId == null ? alias : zoneId);
        }

        String deleteSql() {
            return "DELETE FROM `resource`.`" + table + "` WHERE `" + column + "` = ?";
        }

        void bind(PreparedStatement ps) throws SQLException {
            if (zoneId == null) {
                ps.setString(1, alias);
            } else {
                ps.setInt(1, zoneId);
            }
        }

        static String tokenSummary(List<RowTarget> rows) {
            List<String> values = new ArrayList<String>();
            for (RowTarget row : rows) {
                values.add(row.describe());
            }
            return String.join("+", values);
        }
    }
}
