package com.zyd.game.gameserver.ops.mail;

import java.io.IOException;
import java.io.PrintStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.JdbcProperties;
import com.zyd.game.misc.mail.outbox.JdbcGmMailOutboxStore;

/**
 * <b>GM 邮件投递 CLI</b>：把 {@code platform_gm.user_mail_outbox} 的待投递邮件落到
 * 玩家分片 {@code user_z<originZoneId>.user_mail}，并把撤回同步回分片。
 *
 * <h2>用法</h2>
 * <pre>{@code
 * java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <classpath> \
 *   com.zyd.game.gameserver.ops.mail.MailOutboxDeliverMain \
 *   --gm-db=gm-db.properties \
 *   --resource-db=resource-db.properties \
 *   --apply
 * }</pre>
 * 默认是 <b>dry-run</b>：只解析路由、统计未领取数，不写任何一行。确认无误后加 {@code --apply}。
 *
 * <h2>为什么是离线 CLI</h2>
 * 投递要同时连 GM 库与全部玩家分片。放进游戏服等于游戏服持有 GM 证据库连接；
 * 放进 GM 进程等于 GM 持有全部分片凭据。做成「运维显式跑一次」的进程，
 * 凭据只在这次执行期间存在（与 {@code MailRetentionMain} 同一形态）。
 *
 * <h2>退出码</h2>
 * <ul>
 *   <li>{@code 0}：成功（含 dry-run，以及「本轮没有永久失败」）；</li>
 *   <li>{@code 2}：参数或配置文件错误（消息在 stderr）；</li>
 *   <li>{@code 1}：执行期失败（连不上库 / SQL 报错），或 {@code --apply} 时本轮产生了永久失败
 *       （已过期 / 邮箱满 / id 解不出区号）。调度器应当报警：这些行不会自己好。</li>
 * </ul>
 *
 * <h2>为什么直写 stdout/stderr</h2>
 * 本类是独立 CLI 入口，输出就是给操作者与调度流水线看的结论出口
 * （与 {@code MailRetentionMain} / {@code DdlBatchMain} 同一约定）。
 */
public final class MailOutboxDeliverMain {

    /** 本轮默认最多处理多少行。 */
    static final int DEFAULT_LIMIT = 200;

    /** 每人邮箱总封数的默认上限（超了按发送时间最早删「附件已领取 / 无附件」的邮件）。 */
    static final int DEFAULT_MAILBOX_LIMIT = 500;

    /** 单轮上限的硬顶：再大只会让一次执行的失败面变大，不会更快。 */
    private static final int MAX_LIMIT = 10_000;

    private static final Set<String> KNOWN_ARGS = new LinkedHashSet<>(List.of(
            "gm-db", "resource-db", "limit", "mailbox-limit", "shard-driver", "apply", "now-ms"));

    private MailOutboxDeliverMain() {
    }

    public static void main(String[] args) {
        int exitCode = run(args, System.currentTimeMillis(), System.out, System.err);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    /**
     * 可测试的执行入口（不调用 {@link System#exit(int)}）。
     *
     * @param args  命令行参数
     * @param nowMs 当前时刻（epoch 毫秒）；{@code --now-ms} 可覆盖它
     * @param out   结论输出流
     * @param err   错误与用法输出流
     * @return 退出码（0 成功 / 1 执行失败或有永久失败 / 2 参数或配置错误）
     */
    public static int run(String[] args, long nowMs, PrintStream out, PrintStream err) {
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException e) {
            err.println("参数错误：" + e.getMessage());
            printUsage(err);
            return 2;
        }
        long effectiveNowMs = options.nowMs() == null ? nowMs : options.nowMs();

        Jdbc gmDb;
        Jdbc resourceDb;
        try {
            gmDb = JdbcProperties.open(Path.of(options.gmDbPath()), "GM 库");
            resourceDb = JdbcProperties.open(Path.of(options.resourceDbPath()), "资源库");
        } catch (Exception e) {
            err.println("加载数据库配置失败：" + e.getMessage());
            return 2;
        }

        String shardDriver = options.shardDriver();
        if (shardDriver == null) {
            try {
                shardDriver = readDriver(Path.of(options.resourceDbPath()));
            } catch (RuntimeException e) {
                // 配置刚打开成功、紧接着读不到（被删/被锁）：这仍是「配置问题」，
                // 不是执行期故障 —— 报 2，让调度器把它当配置错而不是「投递失败」。
                err.println("读取分片驱动失败：" + e.getMessage());
                return 2;
            }
        }

        try {
            ShardRouter router = new ShardRouter(resourceDb, shardDriver);
            MailOutboxDeliverer deliverer = new MailOutboxDeliverer(
                    new JdbcGmMailOutboxStore(gmDb), new JdbcMailShardGateway(router),
                    options.mailboxLimit(), options.apply());

            out.println("GM 邮件投递（" + (options.apply() ? "执行" : "dry-run，不会写任何一行") + "）");
            out.println("  当前时刻：" + effectiveNowMs);
            out.println("  分片驱动：" + (shardDriver == null || shardDriver.isBlank()
                    ? "（未配置，按 jdbc:mysql + permitMysqlScheme 处理）" : shardDriver));

            MailOutboxDeliverer.DeliverReport delivered = deliverer.deliver(effectiveNowMs, options.limit());
            printDeliverReport(out, delivered, options.apply());
            MailOutboxDeliverer.WithdrawReport withdrawals =
                    deliverer.syncWithdrawals(effectiveNowMs, options.limit());
            printWithdrawReport(out, withdrawals, options.apply());

            if (options.apply() && delivered.failed() > 0) {
                err.println("本轮有 " + delivered.failed() + " 封邮件被永久判失败（见上面的 FAILED_* 行）："
                        + "这些行不会自己好，需要人工处理（补库存上限 / 确认收件人 id / 延长过期时间后重发）");
                return 1;
            }
            return 0;
        } catch (Exception e) {
            err.println("投递失败：" + e);
            e.printStackTrace(err);
            return 1;
        }
    }

    // ------------------------------------------------------------------ 输出

    private static void printDeliverReport(PrintStream out, MailOutboxDeliverer.DeliverReport report,
                                           boolean apply) {
        out.println("投递：取出 " + report.scanned() + " 封待投递"
                + (apply ? "" : "（dry-run，下面每一行都是「本来会做什么」）"));
        for (MailOutboxDeliverer.Outcome outcome : report.outcomes()) {
            out.println("  [" + outcome.action() + "] outboxId=" + outcome.outboxId()
                    + " userId=" + outcome.userId()
                    + " zone=" + outcome.originZoneId()
                    + " target=" + outcome.target()
                    + (outcome.detail().isEmpty() ? "" : " " + outcome.detail()));
        }
        out.println("  结果：投递 " + report.delivered() + " / 已存在 " + report.alreadyPresent()
                + " / 永久失败 " + report.failed() + " / 待重试 " + report.retryable());
    }

    private static void printWithdrawReport(PrintStream out, MailOutboxDeliverer.WithdrawReport report,
                                            boolean apply) {
        out.println("撤回同步：取出 " + report.scanned() + " 封「已投递且已撤回」");
        for (MailOutboxDeliverer.Outcome outcome : report.outcomes()) {
            out.println("  [" + outcome.action() + "] outboxId=" + outcome.outboxId()
                    + " userId=" + outcome.userId()
                    + " zone=" + outcome.originZoneId()
                    + " target=" + outcome.target()
                    + (outcome.detail().isEmpty() ? "" : " " + outcome.detail()));
        }
        out.println("  结果：同步 " + report.withdrawn() + " / 玩家已领取或已撤回 "
                + report.alreadyClaimed() + " / 待重试 " + report.failed()
                + (apply ? "" : "（dry-run）"));
    }

    // ------------------------------------------------------------------ 参数

    private static Map<String, String> parseArgs(String[] args) {
        Map<String, String> map = new LinkedHashMap<>();
        if (args == null) {
            return map;
        }
        for (String arg : args) {
            if (arg == null || !arg.startsWith("--")) {
                throw new IllegalArgumentException("参数必须以 -- 开头：" + arg);
            }
            if (arg.equals("--apply")) {
                map.put("apply", "true");
                continue;
            }
            int eq = arg.indexOf('=');
            if (eq < 0) {
                throw new IllegalArgumentException("参数必须采用 --key=value 形式（布尔开关 --apply 例外）：" + arg);
            }
            String key = arg.substring(2, eq).trim();
            String value = arg.substring(eq + 1).trim();
            if (!KNOWN_ARGS.contains(key)) {
                throw new IllegalArgumentException("不认识的参数 --" + key
                        + "（支持：" + String.join(", ", KNOWN_ARGS) + "）");
            }
            map.put(key, value);
        }
        return map;
    }

    private static long parseLong(String text, String flag) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(flag + " 必须是整数：" + text, e);
        }
    }

    private static int parsePositiveInt(String text, String flag, int max) {
        long value = parseLong(text, flag);
        if (value < 1) {
            throw new IllegalArgumentException(flag + " 必须 >= 1：" + value);
        }
        if (value > max) {
            throw new IllegalArgumentException(flag + " 过大（上限 " + max + "）：" + value);
        }
        return (int) value;
    }

    /**
     * 读分片驱动类名（只读，用于选 JDBC URL 的 scheme）。
     *
     * <p>不在这里做配置校验 —— 那是 {@link JdbcProperties#open} 的职责，
     * 本方法只在「资源库配置能打开」之后被调用。
     */
    private static String readDriver(Path file) {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            // 走到这里说明 JdbcProperties 已经打开成功过、文件此刻读不了（被删/被锁）。
            // 不静默降级成「空驱动」：那会改变 URL scheme，可能连到不同的驱动实现。
            throw new IllegalStateException("读取资源库配置失败（driver）：" + file.toAbsolutePath()
                    .normalize() + "：" + e.getMessage(), e);
        }
        return properties.getProperty("driver", "").trim();
    }

    private static void printUsage(PrintStream err) {
        err.println("用法：");
        err.println("  java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <classpath> "
                + MailOutboxDeliverMain.class.getName());
        err.println("    --gm-db=<gm-db.properties>          platform_gm 连接配置（outbox）");
        err.println("    --resource-db=<resource.properties> 资源库连接配置（路由表：zoneconfig /"
                + " logicdbsource / physicaldbsource）");
        err.println("    [--limit=<n>]                       每轮最多处理多少行（默认 " + DEFAULT_LIMIT
                + "，上限 " + MAX_LIMIT + "）");
        err.println("    [--mailbox-limit=<n>]               每人邮件总数上限（默认 " + DEFAULT_MAILBOX_LIMIT
                + "）；超了按发送时间最早删「附件已领取 / 无附件」的邮件，未领取的附件邮件不删");
        err.println("    [--shard-driver=<class>]            分片驱动类名；缺省取 --resource-db 的 driver");
        err.println("    [--apply]                           真正执行（缺省 dry-run，不写任何一行）");
        err.println("    [--now-ms=<ms>]                     覆盖「当前时刻」（复现/演练用）");
    }

    /**
     * 解析后的参数（包内可见：用例直接构造它来测边界）。
     *
     * @param gmDbPath       GM 库连接配置
     * @param resourceDbPath 资源库连接配置
     * @param limit          每轮上限
     * @param mailboxLimit   每人邮件总数上限（超了按发送时间最早删「附件已领取 / 无附件」）
     * @param shardDriver    分片驱动类名；{@code null} = 取资源库配置的 driver
     * @param apply          是否真正执行
     * @param nowMs          覆盖当前时刻；{@code null} = 用调用方给的时刻
     */
    record Options(String gmDbPath, String resourceDbPath, int limit, int mailboxLimit,
                   String shardDriver, boolean apply, Long nowMs) {

        static Options parse(String[] args) {
            Map<String, String> raw = parseArgs(args);
            String gmDbPath = raw.get("gm-db");
            if (gmDbPath == null || gmDbPath.isBlank()) {
                throw new IllegalArgumentException("缺少必填参数 --gm-db（outbox 所在的 platform_gm 连接配置）");
            }
            String resourceDbPath = raw.get("resource-db");
            if (resourceDbPath == null || resourceDbPath.isBlank()) {
                throw new IllegalArgumentException("缺少必填参数 --resource-db（路由表所在的资源库连接配置）："
                        + "没有它就只能连到 GM 库，无法知道玩家落在哪个分片");
            }
            int limit = DEFAULT_LIMIT;
            if (raw.containsKey("limit")) {
                limit = parsePositiveInt(raw.get("limit"), "--limit", MAX_LIMIT);
            }
            int mailboxLimit = DEFAULT_MAILBOX_LIMIT;
            if (raw.containsKey("mailbox-limit")) {
                mailboxLimit = parsePositiveInt(raw.get("mailbox-limit"), "--mailbox-limit",
                        Integer.MAX_VALUE);
            }
            String shardDriver = null;
            if (raw.containsKey("shard-driver")) {
                String text = raw.get("shard-driver");
                if (text.isBlank()) {
                    throw new IllegalArgumentException("--shard-driver 不能为空（要按资源库配置走就别传这个参数）");
                }
                shardDriver = text;
            }
            boolean apply = "true".equalsIgnoreCase(raw.get("apply"));
            Long nowMs = null;
            if (raw.containsKey("now-ms")) {
                nowMs = parseLong(raw.get("now-ms"), "--now-ms");
                if (nowMs < 0) {
                    throw new IllegalArgumentException("--now-ms 不能为负：" + nowMs);
                }
            }
            return new Options(gmDbPath, resourceDbPath, limit, mailboxLimit, shardDriver, apply, nowMs);
        }
    }
}
