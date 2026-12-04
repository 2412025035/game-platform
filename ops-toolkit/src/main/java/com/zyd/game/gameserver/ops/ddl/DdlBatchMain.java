package com.zyd.game.gameserver.ops.ddl;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import com.zyd.game.gameserver.ops.OpsEnv;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * <b>离线 DDL 批处理工具的入口</b>：对分片库（{@code user_z*} / {@code zone_u*}）或单库
 * （{@code resource} / {@code platform_*}）按序执行幂等 DDL。
 *
 * <h2>用法</h2>
 * <pre>{@code
 * java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 \
 *      -cp "ops-toolkit/target/classes;ops-toolkit/target/cp.txt;<驱动 jar>" \
 *      com.zyd.game.gameserver.ops.ddl.DdlBatchMain \
 *      --credentials=C:/secure/resource-db.properties \
 *      --sql=db/schema/20-user_z.schema.sql \
 *      --scope=user \
 *      --dry-run
 * }</pre>
 *
 * <h2>参数</h2>
 * <ul>
 *   <li>{@code --credentials=<file>}（可选）：目标实例连接，键 {@code url} / {@code user} /
 *       {@code password}，可选 {@code driver}。口令只从这里读，命令行里<b>没有</b>口令；
 *       不写时读工作目录 {@code ops.properties} 的 {@code dbProperties}。
 *       分片范围时它必须指向<b>资源库</b>（工具从它读库组与实例地址）；单库范围时它指向目标实例即可；</li>
 *   <li>{@code --sql=<file-or-dir>}（必填，可重复）：要执行的脚本；目录取其中全部 {@code *.sql}
 *       并按文件名升序；</li>
 *   <li>{@code --scope=user|zone|all|resource|config|gm|warzone}（缺省 {@code all}）：
 *       前三个是分片库；后六个是单库，库名固定（见 {@link DdlScope}）；</li>
 *   <li>{@code --app-scopes=a/b}（可选）：资源库 {@code AppScopes} 过滤，缺省不过滤；
 *       <b>只对分片范围生效</b>，单库范围会提示后忽略；</li>
 *   <li>{@code --dry-run}（可选）：只打印计划，不连目标库、不执行任何写语句；</li>
 *   <li>{@code --report=<file>}（可选，缺省 {@code ddl-batch-report.txt}）：执行结果落盘。</li>
 * </ul>
 *
 * <h2>退出码</h2>
 * <ul>
 *   <li>{@code 0}：全部成功（或 dry-run 计划已打印）；</li>
 *   <li>{@code 2}：参数/配置/脚本错误，或<b>计划为空</b>（没有匹配的库 —— 静默成功会被读成「已建好」）；</li>
 *   <li>{@code 1}：执行失败（详情在报告里，含原始错误与剩余未执行列表）。</li>
 * </ul>
 *
 * <h2>输出通道</h2>
 * 本类的 {@code System.out} 是<b>报告出口</b>（CLI 的产物），不是日志 ——
 * 与 {@code LocalResourceDbInitializer} / {@code ResourceDbProbe} 同一约定。
 * 错误摘要走 {@code System.err}（便于流水线只收失败）。
 *
 * <p><b>并发</b>：单线程 CLI，无共享可变状态。
 */
public final class DdlBatchMain {

    private static final String DEFAULT_REPORT = "ddl-batch-report.txt";

    private DdlBatchMain() {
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
        if (options.help) {
            printUsage();
            return;
        }
        try {
            run(options);
        } catch (IllegalArgumentException e) {
            System.err.println("参数/配置错误：" + e.getMessage());
            System.exit(2);
        } catch (Throwable t) {
            System.err.println("DDL 批处理失败：" + t);
            t.printStackTrace();
            System.exit(1);
        }
    }

    private static void run(Options options) throws Exception {
        Properties credentials = loadCredentials(options.credentials);
        String url = require(credentials, "url", options.credentials);
        String user = require(credentials, "user", options.credentials);
        String password = credentials.getProperty("password", "");
        String driver = credentials.getProperty("driver", "").trim();

        JdbcConnectionFactory connectionFactory = JdbcConnectionFactory.driverManager(driver);
        DdlPlan plan;
        if (options.scope.isSharded()) {
            JdbcDatabaseScanner scanner = new JdbcDatabaseScanner(connectionFactory);
            Jdbc resourceJdbc = new Jdbc(new DriverManagerDataSource(url, user, password));
            DdlTargetDiscovery discovery = DdlTargetDiscovery.of(resourceJdbc, options.appScopes, scanner);
            plan = discovery.discover(options.scope);
        } else {
            if (options.appScopes.length > 0) {
                System.err.println("提示：--app-scopes 只对分片库生效，单库范围 " + options.scope.cliValue()
                        + " 忽略它");
            }
            // 单库不扫实例：库名由 scope 给出，执行期 setCatalog 失败会指出「库不存在 / 连错实例」。
            plan = DdlTargetDiscovery.single(new DdlInstance(url, user, password), options.scope);
        }
        if (plan.isEmpty()) {
            throw new IllegalArgumentException("计划为空：没有匹配到 " + options.scope.cliValue()
                    + " 范围的库。检查：① 资源库 LogicDbSource 是否登记了 user_z* / zone_u*；"
                    + "② availableDbGroups 是否包含它们所在的库组；③ --scope 是否写错");
        }

        List<DdlScript> scripts = new ArrayList<DdlScript>();
        for (Path sqlPath : options.sqlPaths) {
            scripts.addAll(DdlScriptLoader.load(sqlPath));
        }
        rejectUseStatements(scripts);
        List<DdlScript> matching = scriptsForScope(options.scope, scripts);
        List<String> statements = DdlExecutor.flatten(matching);
        if (statements.isEmpty()) {
            throw new IllegalArgumentException("脚本里没有任何可执行语句："
                    + "检查 --sql 是否指向了正确的文件（空文件 / 全是注释都会被拒绝）");
        }

        System.out.println("DDL 批处理：scope=" + options.scope.cliValue()
                + " scripts=" + matching.size() + "/" + scripts.size() + " statements=" + statements.size()
                + (options.dryRun ? " dryRun=true" : ""));
        for (String line : plan.describe()) {
            System.out.println(line);
        }
        if (options.dryRun) {
            System.out.println("dry-run：以上为计划，未连接目标库、未执行任何语句");
            return;
        }

        DdlExecutor executor = new DdlExecutor(
                new JdbcDdlStatementRunner(connectionFactory));
        DdlReport report = executor.execute(plan, options.scope, matching);
        report.writeTo(options.report);
        for (String line : report.lines()) {
            System.out.println(line);
        }
        System.out.println("报告已写入：" + options.report.toAbsolutePath().normalize());
        if (!report.ok()) {
            System.exit(1);
        }
    }

    /**
     * 脚本里出现 {@code USE} 一律失败（所有 scope，不再只限分片）。
     *
     * <p><b>为什么</b>：目标库由 {@code --scope} 与文件名里的 target 决定，执行器先
     * {@code setCatalog(库)} 再逐条执行。脚本里一条 {@code USE} 会把连接切走，
     * 后续的 {@code CREATE TABLE} 就落到另一个库上 —— 报告写的是 user_z7、实际改的是 platform_x，
     * 而且不报错。
     */
    private static void rejectUseStatements(List<DdlScript> scripts) {
        for (DdlScript script : scripts) {
            for (String statement : SqlStatementSplitter.split(script.text())) {
                if (statement.trim().toUpperCase(java.util.Locale.ROOT).startsWith("USE ")) {
                    throw new IllegalArgumentException("<DdlBatchMain> 脚本 " + script.name()
                            + " 里不能有 USE 语句：" + statement.trim()
                            + "。目标库由 --scope 与文件名里的 target 决定（见 db/README.md）");
                }
            }
        }
    }

    /**
     * 只保留目标库与 {@code --scope} 对得上的脚本。
     *
     * <p>目标库来自文件名（{@code [NN-]<target>.<kind>.sql}）：单库 scope 要求 target 等于该库；
     * 分片 scope 要求 target 是分片前缀（{@code user_z} / {@code zone_u}）且被 scope 接受；
     * {@code server} 目标（只建库）永远不匹配（建库是 {@code LocalResourceDbInitializer} 的事）。
     *
     * <p><b>为什么是「过滤」而不是「有不匹配就失败」</b>：运维最常见的用法是
     * {@code --sql=db/schema --scope=user}（把整个目录交给工具）。逐文件挑会漏文件，
     * 而「只跑匹配的那些」与执行器的「按（脚本 × 库）过滤」是同一语义。
     * 一个都不匹配时才失败，并在消息里列出每个脚本的目标 —— 那种情况一定是 scope 或文件给错了。
     */
    static List<DdlScript> scriptsForScope(DdlScope scope, List<DdlScript> scripts) {
        List<DdlScript> matching = new ArrayList<DdlScript>();
        List<String> found = new ArrayList<String>();
        for (DdlScript script : scripts) {
            String target = script.serverTarget() ? DdlScript.TARGET_SERVER : script.target();
            found.add(script.name() + "→" + target);
            if (script.serverTarget()) {
                continue;
            }
            boolean ok = scope.isSharded()
                    ? script.sharded() && scope.acceptsShardToken(script.target())
                    : !script.sharded() && scope.databases().get(0).equals(script.target());
            if (ok) {
                matching.add(script);
            }
        }
        if (matching.isEmpty()) {
            throw new IllegalArgumentException("<DdlBatchMain> 没有脚本的目标与 --scope=" + scope.cliValue()
                    + " 匹配。脚本目标：" + found
                    + "。单库 scope 要同名脚本（如 --scope=config ↔ 11-platform_config.schema.sql），"
                    + "分片 scope 要 user_z / zone_u 脚本（如 20-user_z.schema.sql）");
        }
        return matching;
    }

    private static Properties loadCredentials(Path file) {
        Path normalized = file.toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalized)) {
            throw new IllegalArgumentException("找不到 --credentials 文件：" + normalized);
        }
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(normalized, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了 --credentials 文件：" + normalized, e);
        }
        return properties;
    }

    private static String require(Properties properties, String key, Path source) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("--credentials 文件缺少键「" + key + "」：" + source
                    + "（需要 url / user / password）");
        }
        return value.trim();
    }

    private static void printUsage() {
        System.err.println("用法：DdlBatchMain [--credentials=<properties>] --sql=<file-or-dir> [--sql=...]");
        System.err.println("                   [--scope=user|zone|all|resource|config|gm|warzone]");
        System.err.println("                   [--app-scopes=a/b] [--dry-run] [--report=<file>]");
        System.err.println("  （不写 --credentials 时读工作目录 ops.properties 的 dbProperties）");
        System.err.println("  --credentials  目标实例连接（url / user / password，可选 driver）；口令只从这里读");
        System.err.println("                 分片范围时它必须指向资源库（工具从它读库组与实例地址）");
        System.err.println("  --sql          要执行的幂等脚本；目录取其中全部 *.sql（按文件名升序）");
        System.err.println("  --scope        缺省 all（分片库）；单库取值见上，库名固定：");
        System.err.println("                 resource=resource / config=platform_config /");
        System.err.println("                 gm=platform_gm / warzone=platform_warzone");
        System.err.println("  --dry-run      只打印计划，不执行");
        System.err.println("  --report       缺省 " + DEFAULT_REPORT);
    }

    /** 命令行参数。 */
    static final class Options {

        Path credentials;

        final List<Path> sqlPaths = new ArrayList<Path>();

        DdlScope scope = DdlScope.ALL;

        String[] appScopes = new String[0];

        boolean dryRun;

        Path report = Paths.get(DEFAULT_REPORT);

        boolean help;

        static Options parse(String[] args) {
            Options options = new Options();
            if (args == null) {
                return options;
            }
            for (String arg : args) {
                if (arg == null) {
                    continue;
                }
                if ("--help".equals(arg) || "-h".equals(arg)) {
                    options.help = true;
                } else if (arg.startsWith("--credentials=")) {
                    options.credentials = Paths.get(value(arg, "--credentials="));
                } else if (arg.startsWith("--sql=")) {
                    options.sqlPaths.add(Paths.get(value(arg, "--sql=")));
                } else if (arg.startsWith("--scope=")) {
                    options.scope = DdlScope.parse(value(arg, "--scope="));
                } else if (arg.startsWith("--app-scopes=")) {
                    options.appScopes = value(arg, "--app-scopes=").split("/");
                } else if ("--dry-run".equals(arg)) {
                    options.dryRun = true;
                } else if (arg.startsWith("--report=")) {
                    options.report = Paths.get(value(arg, "--report="));
                } else {
                    throw new IllegalArgumentException("不认识的参数：" + arg);
                }
            }
            if (options.help) {
                return options;
            }
            if (options.credentials == null) {
                options.credentials = OpsEnv.dbProperties();
            }
            if (options.credentials == null) {
                throw new IllegalArgumentException(OpsEnv.hint("dbProperties", "--credentials"));
            }
            if (options.sqlPaths.isEmpty()) {
                throw new IllegalArgumentException("缺少 --sql=<file-or-dir>（可重复）");
            }
            return options;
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
