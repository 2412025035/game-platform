package com.zyd.game.rpc.warzone.publish;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.misc.warzone.PartitionPlan;
import com.zyd.game.misc.warzone.WarZoneRule;
import com.zyd.game.misc.warzone.publish.PublicationSchedule;
import com.zyd.game.misc.warzone.publish.PublishMode;
import com.zyd.game.misc.warzone.publish.PublishResult;
import com.zyd.game.misc.warzone.publish.RuleLookup;
import com.zyd.game.rpc.warzone.store.JdbcWarZoneRuleSource;
import com.zyd.game.rpc.warzone.store.JdbcWarZoneStore;
import com.zyd.game.rpc.warzone.store.JdbcZoneDirectorySource;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.PrintStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * <b>受控发布角色的进程入口</b>：两种模式，同一份配置与同一套存储语义。
 *
 * <ol>
 *   <li><b>常驻模式</b>（缺省）：读配置 → 装配 {@link WarZonePublishRole} → 等关闭信号 → 逆序关闭。
 *       这是「谁在何时 {@code start()} / {@code close()}」的第一个答案；</li>
 *   <li><b>人工发布模式</b>（{@code --manual-publish}）：一次性写入，不启动调度也不监听端口。
 *       给 GM / 运维在「自动调度不该发、但人要发」时用（活动临时开、内容修正）。</li>
 * </ol>
 *
 * <p><b>为什么人工发布做成一次性的命令行，而不是一个管理通道</b>：发布进程没有管理通道，
 * 而新开一个网络管理口就要先定「谁有权限、怎么鉴权、审计落到哪」——那是另一件事。
 * 一次性的命令行由<b>操作系统级访问权</b>（能读到配置与库口令的人）来授权，操作者必须显式给
 * {@code --operator}，与常驻调度共用同一份 {@link StoreBackedPublicationService}
 * （乐观锁、幂等、强改判定全部一样）。将来要做管理通道时，它调的还是这几个方法。
 *
 * <p><b>两种模式的共同点（改这块前必须知道）</b>：
 * <ul>
 *   <li><b>不绕乐观锁</b>：{@code --expected-revision} 不给就读当前修订号；给了就按给的值判 ——
 *       猜 0 在已有发布时必然冲突，猜大了会静默覆盖别人的改动；</li>
 *   <li><b>不绕「本期不开」</b>：规则是 {@code NotScheduled}（运营登记「本期停开」）时人工发布被拒绝 ——
 *       要开就改规则，不要在发布路径上绕过它；规则缺失（{@code Missing}）也拒绝，因为那说明没人安排这一期；</li>
 *   <li><b>强改必须显式</b>：{@code --force} 才用 {@link PublishMode#FORCE}。同期重发 / 生效期内替换会把
 *       当前这一期切成两段，只有人能决定。</li>
 * </ul>
 *
 * <p><b>常驻模式的启动期失败一律响亮</b>：无 slf4j 绑定 / 驱动缺失 / 连不上库 → 拒绝启动（退出码 1）。
 * <b>人工模式不要求日志绑定</b>：它是一次性命令，结论写在 stdout（{@code MANUAL_*} 行），
 * 没有「在跑但没人看得见」的问题。
 *
 * <p><b>为什么这里直写 {@code System.out}（不是漏改）</b>：{@code READY} / {@code STOPPED} /
 * {@code MANUAL_*} 是<b>给脚本与自动化解析的</b>协议行（仓库约定的例外之一：协议与数据通道）。
 * 框架日志走 appender，部署里可能落文件，脚本不能依赖它。用法错误与启动失败写 stderr：
 * 它们发生在日志设施可用之前，而且退出码本身就是判据。
 *
 * <p><b>并发</b>：单线程 main。常驻模式的关闭只发生在两条路径（shutdown hook 线程 / main 自己），
 * 用 {@link AtomicBoolean} 保证 {@code close()} 只执行一次；{@link WarZonePublishRole#close()}
 * 自身也幂等，两道保险不冲突。人工模式不创建线程。
 */
public final class WarZonePublishProcess {

    /** 给脚本解析的就绪行前缀；改它等于改协议（部署脚本与用例都按这一行判「起来了」）。 */
    static final String READY_PREFIX = "[WarZonePublish] READY ";

    /** 给脚本解析的关闭行前缀；带上计数，便于自动化断言「确实跑过 tick」。 */
    static final String STOPPED_PREFIX = "[WarZonePublish] STOPPED ";

    /** 人工发布成功（新版本）。 */
    static final String MANUAL_PUBLISHED_PREFIX = "[WarZonePublish] MANUAL_PUBLISHED ";

    /** 人工发布命中幂等（内容与当前版本相同，没有产生新版本）—— 这<b>不是</b>失败。 */
    static final String MANUAL_IDEMPOTENT_PREFIX = "[WarZonePublish] MANUAL_IDEMPOTENT ";

    /** 人工发布冲突（修订号不是最新 / 未声明的强改）—— 重读修订号再试。 */
    static final String MANUAL_CONFLICT_PREFIX = "[WarZonePublish] MANUAL_CONFLICT ";

    /** 人工发布被拒绝（规则缺失 / 本期不开 / 计算失败）。 */
    static final String MANUAL_REJECTED_PREFIX = "[WarZonePublish] MANUAL_REJECTED ";

    /** 人工发布时发生异常（存储 / 网络）。 */
    static final String MANUAL_FAILED_PREFIX = "[WarZonePublish] MANUAL_FAILED ";

    private static final int EXIT_OK = 0;

    private static final int EXIT_STARTUP_FAILED = 1;

    private static final int EXIT_USAGE = 2;

    /** 冲突：脚本据此「重读修订号再试」，与「配置错」「起不来」区分开。 */
    private static final int EXIT_CONFLICT = 3;

    private WarZonePublishProcess() {
    }

    /**
     * 进程入口。
     *
     * @param args {@code --config=<properties>}（必需）；常驻模式另有 {@code --seconds=<n>}；
     *             人工模式用 {@code --manual-publish --operator=<名> [--from-ms] [--to-ms] [--force]
     *             [--expected-revision]}；{@code --help}
     */
    public static void main(String[] args) {
        int code = run(args, System.out, System.err);
        if (code != EXIT_OK) {
            // 成功时不用 System.exit：让非 daemon 线程自然结束（常驻模式的调度线程是 daemon，已随 close 停掉）。
            System.exit(code);
        }
    }

    /**
     * 可测的运行体：不调 {@code System.exit}，输出走传入的流。
     *
     * @param args 命令行参数
     * @param out  协议行（READY / STOPPED / MANUAL_*）与 {@code --help} 的出口
     * @param err  用法错误与启动失败的出口
     * @return 退出码：0 = 成功；1 = 启动/执行失败；2 = 用法或配置错误；3 = 人工发布冲突
     */
    static int run(String[] args, PrintStream out, PrintStream err) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            err.println("[WarZonePublish] " + e.getMessage());
            printUsage(err);
            return EXIT_USAGE;
        }
        if (options.help()) {
            printUsage(out);
            return EXIT_OK;
        }

        PublishProcessConfig config;
        try {
            config = PublishProcessConfig.parse(readProperties(options.config()), options.config());
        } catch (IOException e) {
            err.println("[WarZonePublish] 读不了配置文件 " + options.config().toAbsolutePath().normalize()
                    + "：" + e);
            return EXIT_USAGE;
        } catch (IllegalArgumentException e) {
            err.println("[WarZonePublish] 配置不可用：" + e.getMessage());
            return EXIT_USAGE;
        }

        if (options.manualPublish()) {
            return runManualPublish(config, options, out, err);
        }

        if (!Slf4jLogSink.bindingPresent()) {
            // 拒绝启动而不是「跑起来但什么都看不到」：常驻进程唯一的观测出口就是结构化日志
            // （warzone.tick / warzone.tick.alerts / warzone.tick.failed），没有绑定时这些全部进 NOP。
            err.println("[WarZonePublish] 没有 slf4j 绑定，拒绝启动：tick 日志与告警会被静默丢弃，"
                    + "进程「在跑」但没人能看见。把 log4j-slf4j2-impl / logback / slf4j-simple 之一加到 classpath。");
            return EXIT_STARTUP_FAILED;
        }

        Databases databases;
        try {
            databases = Databases.open(config);
        } catch (ClassNotFoundException e) {
            err.println("[WarZonePublish] JDBC 驱动不在 classpath：" + e.getMessage()
                    + "（本工程不声明驱动依赖 —— MySQL Connector/J 是 GPL-2.0；把驱动 jar 加到 -cp）");
            return EXIT_STARTUP_FAILED;
        } catch (SQLException e) {
            // 启动期连不上就退出：让它「每 60 秒打一条 tick.failed」等于把一个配置错误伪装成运行期故障。
            err.println("[WarZonePublish] 启动前连库失败：" + e.getMessage());
            return EXIT_STARTUP_FAILED;
        }

        WarZonePublishRole role = new WarZonePublishRole(databases.warzone(), config.role(),
                new JdbcWarZoneRuleSource(databases.warzone()),
                new JdbcZoneDirectorySource(databases.directory(), System::currentTimeMillis),
                new Slf4jLogSink(),
                config.placementOptions().orElse(null));
        int port;
        try {
            port = role.start();
        } catch (RuntimeException e) {
            err.println("[WarZonePublish] 启动失败（" + config.role().purpose() + "）：" + e);
            role.close();
            return EXIT_STARTUP_FAILED;
        }
        out.println(READY_PREFIX + "purpose=" + config.role().purpose() + " grpcPort=" + port
                + " tickIntervalMs=" + config.role().tickIntervalMs()
                + " placement=" + config.placement().enabled());

        AtomicBoolean closed = new AtomicBoolean();
        Runnable closeOnce = () -> {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            role.close();
            out.println(STOPPED_PREFIX + "purpose=" + config.role().purpose()
                    + " tickCount=" + role.tickCount() + " failedTickCount=" + role.failedTickCount());
        };
        CountDownLatch stopped = new CountDownLatch(1);
        Thread hook = new Thread(() -> {
            closeOnce.run();
            stopped.countDown();
        }, "warzone-publish-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            if (options.seconds() > 0) {
                // 到点即关：冒烟与自动化靠它拿到「跑过一轮、干净退出」的证据，不必发信号。
                stopped.await(options.seconds(), TimeUnit.SECONDS);
            } else {
                stopped.await();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            closeOnce.run();
            removeHook(hook);
        }
        return EXIT_OK;
    }

    /**
     * 人工发布：一次写入，不启动调度、不监听端口。
     *
     * <p>生效区间：{@code --from-ms} 缺省取<b>当前周期</b>的起点，{@code --to-ms} 缺省取同一周期的终点。
     * 这样最常用的「把当前这一期按规则发出来」不需要算时间戳；要发未来期就给 {@code --from-ms}。
     */
    private static int runManualPublish(PublishProcessConfig config, Options options, PrintStream out,
                                        PrintStream err) {
        Databases databases;
        try {
            databases = Databases.open(config);
        } catch (ClassNotFoundException e) {
            err.println("[WarZonePublish] JDBC 驱动不在 classpath：" + e.getMessage());
            return EXIT_STARTUP_FAILED;
        } catch (SQLException e) {
            err.println("[WarZonePublish] 连库失败：" + e.getMessage());
            return EXIT_STARTUP_FAILED;
        }

        String purpose = config.role().purpose();
        PublicationSchedule schedule = config.role().schedule();
        long fromMs = options.fromMs() != null ? options.fromMs()
                : schedule.windowFor(System.currentTimeMillis()).effectiveFromMs();
        PublicationSchedule.PeriodWindow window = schedule.windowFor(fromMs);
        long toMs = options.toMs() != null ? options.toMs() : window.effectiveToMs();
        if (toMs != -1 && toMs <= fromMs) {
            err.println("[WarZonePublish] 生效区间必须非空：fromMs=" + fromMs + "，toMs=" + toMs);
            return EXIT_USAGE;
        }

        RuleLookup lookup;
        try {
            lookup = new JdbcWarZoneRuleSource(databases.warzone()).ruleFor(purpose, window.periodKey());
        } catch (RuntimeException e) {
            err.println(MANUAL_REJECTED_PREFIX + "periodKey=" + window.periodKey() + " reason=读取规则失败："
                    + e.getMessage());
            return EXIT_STARTUP_FAILED;
        }
        if (lookup instanceof RuleLookup.Missing missing) {
            err.println(MANUAL_REJECTED_PREFIX + "periodKey=" + window.periodKey()
                    + " reason=这一期没有登记规则（" + missing.reason() + "）");
            return EXIT_STARTUP_FAILED;
        }
        if (lookup instanceof RuleLookup.NotScheduled notScheduled) {
            // 人工发布不绕过「本期不开」：那是运营的明确安排。要开就改规则，让发布记录里能看出是谁改的。
            err.println(MANUAL_REJECTED_PREFIX + "periodKey=" + window.periodKey()
                    + " reason=这一期登记为不开（" + notScheduled.reason() + "）");
            return EXIT_STARTUP_FAILED;
        }
        WarZoneRule rule = ((RuleLookup.Found) lookup).rule();

        JdbcWarZoneStore store = new JdbcWarZoneStore(databases.warzone());
        StoreBackedPublicationService service = new StoreBackedPublicationService(store);
        PartitionPlan plan;
        try {
            plan = service.preview(rule,
                    new JdbcZoneDirectorySource(databases.directory(), System::currentTimeMillis).get(),
                    window.basisMs());
        } catch (RuntimeException e) {
            err.println(MANUAL_REJECTED_PREFIX + "periodKey=" + window.periodKey() + " reason=计算划分失败："
                    + e.getMessage()
                    + "（若原因是 BASIS_TIME_INVALID：目录快照此刻才创建，早于周期起点的这一期不能回算；"
                    + "用 --from-ms=<下一期起点> 发布下一期）");
            return EXIT_STARTUP_FAILED;
        }

        long expectedRevision = options.expectedRevision() != null
                ? options.expectedRevision()
                : store.currentRevision(purpose);
        PublishResult result;
        try {
            result = service.publish(purpose, plan, fromMs, toMs, expectedRevision, options.operator(),
                    options.force() ? PublishMode.FORCE : PublishMode.NORMAL);
        } catch (IllegalArgumentException e) {
            // 存储把「未声明的强改」当参数错误抛（有意：静默返回冲突会让调用方无限重试）。
            // 对运维来说这就是「要么加 --force、要么别发」，所以归到冲突（3）而不是执行失败（1）。
            out.println(MANUAL_CONFLICT_PREFIX + "periodKey=" + plan.periodKey() + " reason=" + e.getMessage());
            return EXIT_CONFLICT;
        } catch (RuntimeException e) {
            err.println(MANUAL_FAILED_PREFIX + "periodKey=" + plan.periodKey() + " reason="
                    + e.getClass().getSimpleName() + " - " + e.getMessage());
            return EXIT_STARTUP_FAILED;
        }

        if (result.published()) {
            out.println(MANUAL_PUBLISHED_PREFIX + "periodKey=" + plan.periodKey()
                    + " version=" + result.snapshotVersion()
                    + " revision=" + result.revision()
                    + " operator=" + options.operator()
                    + " digest=" + plan.digest());
            return EXIT_OK;
        }
        if (result.snapshotVersion() > 0) {
            // 幂等命中：内容与当前版本相同，没有产生新版本。这不是失败（重复执行同一条命令是正常的）。
            out.println(MANUAL_IDEMPOTENT_PREFIX + "periodKey=" + plan.periodKey()
                    + " version=" + result.snapshotVersion()
                    + " revision=" + result.revision()
                    + " reason=" + result.reason());
            return EXIT_OK;
        }
        out.println(MANUAL_CONFLICT_PREFIX + "periodKey=" + plan.periodKey()
                + " currentRevision=" + result.revision()
                + " reason=" + result.reason()
                + "（重读修订号再试；同期重发或生效期内替换要加 --force）");
        return EXIT_CONFLICT;
    }

    /**
     * 把配置读成 {@link Properties}。
     *
     * <p><b>按 UTF-8 读</b>，不是 {@code Properties} 默认的 ISO-8859-1：配置文件里写中文注释是常态，
     * 按 ISO-8859-1 读只会让注释变乱码 —— 值全是 ASCII 时不会报错，于是没人会发现。
     */
    private static Properties readProperties(Path path) throws IOException {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        return properties;
    }

    /** 两个库的连接（一次性进程不池化：每轮几条查询，DriverManager 足够）。 */
    private record Databases(DataSource warzone, DataSource directory) {

        private static Databases open(PublishProcessConfig config) throws ClassNotFoundException, SQLException {
            loadDrivers(config);
            DataSource warzone = new DriverManagerDataSource(config.warzone().url(), config.warzone().user(),
                    config.warzone().password());
            DataSource directory = new DriverManagerDataSource(config.directory().url(),
                    config.directory().user(), config.directory().password());
            probe(warzone, config.warzone());
            probe(directory, config.directory());
            return new Databases(warzone, directory);
        }

        private static void loadDrivers(PublishProcessConfig config) throws ClassNotFoundException {
            Set<String> drivers = new LinkedHashSet<>();
            drivers.add(config.warzone().driver());
            drivers.add(config.directory().driver());
            for (String driver : drivers) {
                Class.forName(driver);
            }
        }

        /** 只验证「能连上」：缺表/缺列属于 SQL 语义，会在首轮 tick / 人工发布时以明确错误出现。 */
        private static void probe(DataSource dataSource, PublishProcessConfig.Database database)
                throws SQLException {
            try (Connection ignored = dataSource.getConnection()) {
                // 连接拿到即可；关掉由 try-with-resources 负责。
            } catch (SQLException e) {
                throw new SQLException("连不上「" + database.label() + "」" + database.url() + "："
                        + e.getMessage(), e.getSQLState(), e.getErrorCode(), e);
            }
        }
    }

    private static void removeHook(Thread hook) {
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException e) {
            // JVM 已经在关闭（信号路径）：hook 正在跑或即将跑，closeOnce 会挡住第二次关闭。
        }
    }

    private static void printUsage(PrintStream stream) {
        stream.println("用法：java -cp <server-rpc + 依赖 + JDBC 驱动 + 日志绑定> "
                + WarZonePublishProcess.class.getName() + " --config=<properties 文件> [选项]");
        stream.println("常驻模式（缺省）：");
        stream.println("  --seconds=<n>     跑 n 秒后自行关闭（冒烟/自动化）；0 或缺省 = 常驻，等 SIGTERM / Ctrl+C");
        stream.println("人工发布模式：");
        stream.println("  --manual-publish  一次性写入（不启动调度、不监听端口）");
        stream.println("  --operator=<名>   必需。操作来源（账号/工单号），会进发布记录");
        stream.println("  --from-ms=<ms>    生效起点；缺省 = 当前周期的起点");
        stream.println("  --to-ms=<ms>      生效终点（不含）；-1 = 直到下一个版本；缺省 = 该周期的终点");
        stream.println("  --expected-revision=<n>  乐观锁令牌；缺省 = 读当前修订号");
        stream.println("  --force           明确强改（同期重发 / 生效期内替换）");
        stream.println("通用：");
        stream.println("  --config=<path>   必需。发布进程配置；键表见 server-rpc/docs/roles-and-data.md §7");
        stream.println("  --help            打印本说明");
        stream.println("退出码：0 = 成功；1 = 启动/执行失败；2 = 用法或配置错误；3 = 人工发布冲突");
    }

    /** 命令行参数。 */
    private record Options(Path config, long seconds, boolean help, boolean manualPublish, String operator,
                           Long fromMs, Long toMs, boolean force, Long expectedRevision) {

        private static Options parse(String[] args) {
            Path config = null;
            long seconds = 0L;
            boolean help = false;
            boolean manualPublish = false;
            String operator = null;
            Long fromMs = null;
            Long toMs = null;
            boolean force = false;
            Long expectedRevision = null;
            List<String> unknown = new ArrayList<>();
            for (String arg : args) {
                if (arg.equals("--help") || arg.equals("-h")) {
                    help = true;
                } else if (arg.equals("--manual-publish")) {
                    manualPublish = true;
                } else if (arg.equals("--force")) {
                    force = true;
                } else if (arg.startsWith("--config=")) {
                    String value = arg.substring("--config=".length());
                    if (value.isBlank()) {
                        throw new IllegalArgumentException("--config= 后面要给文件路径");
                    }
                    config = Path.of(value);
                } else if (arg.startsWith("--seconds=")) {
                    seconds = parseLong("--seconds", arg.substring("--seconds=".length()));
                    if (seconds < 0) {
                        throw new IllegalArgumentException("--seconds 不能为负：" + seconds);
                    }
                } else if (arg.startsWith("--operator=")) {
                    operator = arg.substring("--operator=".length()).trim();
                } else if (arg.startsWith("--from-ms=")) {
                    fromMs = parseLong("--from-ms", arg.substring("--from-ms=".length()));
                } else if (arg.startsWith("--to-ms=")) {
                    toMs = parseLong("--to-ms", arg.substring("--to-ms=".length()));
                } else if (arg.startsWith("--expected-revision=")) {
                    expectedRevision = parseLong("--expected-revision",
                            arg.substring("--expected-revision=".length()));
                    if (expectedRevision < 0) {
                        throw new IllegalArgumentException("--expected-revision 不能为负：" + expectedRevision);
                    }
                } else {
                    unknown.add(arg);
                }
            }
            if (!unknown.isEmpty()) {
                // 不忽略不认识的参数：那会让「我明明传了 --config」变成一次静默的空跑。
                throw new IllegalArgumentException("不认识的参数 " + unknown
                        + "（只接受 --config / --seconds / --manual-publish / --operator / --from-ms / --to-ms"
                        + " / --expected-revision / --force / --help）");
            }
            if (!help && config == null) {
                throw new IllegalArgumentException("缺少 --config=<properties 文件>");
            }
            if (manualPublish) {
                if (operator == null || operator.isBlank()) {
                    // 发布记录要能回答「是谁改的」：编一个来源比空着更糟（事后追责会指向不存在的人）。
                    throw new IllegalArgumentException("--manual-publish 必须给 --operator=<账号或工单号>");
                }
                if (seconds > 0) {
                    throw new IllegalArgumentException("--seconds 只用于常驻模式，不能与 --manual-publish 同时给");
                }
            } else {
                // 这几个参数只在人工模式有意义；给了却没开人工模式，说明使用者以为自己在做人工发布 ——
                // 静默忽略会让他以为「已经发过了」。
                if (operator != null || fromMs != null || toMs != null || force || expectedRevision != null) {
                    throw new IllegalArgumentException("--operator / --from-ms / --to-ms / --expected-revision / --force"
                            + " 只用于 --manual-publish（本次没给这个开关）");
                }
            }
            return new Options(config, seconds, help, manualPublish, operator, fromMs, toMs, force,
                    expectedRevision);
        }

        private static long parseLong(String option, String value) {
            try {
                return Long.parseLong(value.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(option + "=「" + value + "」不是整数");
            }
        }
    }
}
