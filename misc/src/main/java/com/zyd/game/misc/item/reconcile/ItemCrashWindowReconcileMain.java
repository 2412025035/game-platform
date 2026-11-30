package com.zyd.game.misc.item.reconcile;

import java.io.IOException;
import java.io.PrintStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

/**
 * <b>物品崩溃窗口对账 CLI</b>：供运维在游戏服异常重启/崩溃后或定期巡检时运行。
 *
 * <p><b>用法</b>（参数全部用 {@code --key=value}，口令只放在仓库外的 properties 文件中）：
 * <pre>{@code
 * java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <classpath> \
 *   com.zyd.game.misc.item.reconcile.ItemCrashWindowReconcileMain \
 *   --gm-db=gm-db.properties \
 *   --item-db=item-db.properties \
 *   --window-minutes=60 \
 *   --out=reconcile-out
 * }</pre>
 * 也可以用 {@code --since-ms=<ms>} 与 {@code --until-ms=<ms>} 精确指定闭区间时间窗。
 *
 * <p><b>退出码约定</b>：
 * <ul>
 *   <li>{@code 0}：窗口内全部命令已对齐（无崩溃窗口缺失、无未决、无异常）；</li>
 *   <li>{@code 1}：发现至少一条需要关注的差异/缺失/异常（详情已落盘到 {@code --out}）；</li>
 *   <li>{@code 2}：命令行参数、配置文件或驱动加载错误。</li>
 * </ul>
 *
 * <p><b>为什么直写 stdout/stderr</b>：本类是独立 CLI 入口，{@code misc} 模块刻意不绑定任何日志实现
 * （见 {@code MiscClasspathIsolationTest}），这里的输出就是给操作者与调度流水线看的结论出口。
 */
public final class ItemCrashWindowReconcileMain {

    private static final long DEFAULT_WINDOW_MINUTES = 60L;
    private static final Set<String> KNOWN_DB_KEYS =
            new LinkedHashSet<>(List.of("url", "user", "password", "driver"));
    private static final Set<String> KNOWN_ARGS = new LinkedHashSet<>(List.of(
            "gm-db", "item-db", "out", "since-ms", "until-ms", "window-minutes"));

    private ItemCrashWindowReconcileMain() {
    }

    public static void main(String[] args) {
        int exitCode = run(args, Clock.systemUTC(), System.out, System.err);
        if (exitCode != 0) {
            System.exit(exitCode);
        }
    }

    /**
     * 可测试的执行入口（不调用 {@link System#exit(int)}）。
     *
     * @param args  命令行参数
     * @param clock 用于计算 {@code --window-minutes} 的时钟
     * @param out   结论输出流
     * @param err   错误与用法输出流
     * @return 退出码（0 全部对齐 / 1 发现差异 / 2 参数或配置错误）
     */
    public static int run(String[] args, Clock clock, PrintStream out, PrintStream err) {
        Map<String, String> options;
        try {
            options = parseArgs(args);
        } catch (IllegalArgumentException e) {
            err.println("参数错误：" + e.getMessage());
            printUsage(err);
            return 2;
        }

        String gmDbPath = options.get("gm-db");
        String itemDbPath = options.get("item-db");
        String outDirPath = options.get("out");
        List<String> missing = new ArrayList<>();
        if (gmDbPath == null || gmDbPath.isBlank()) {
            missing.add("--gm-db");
        }
        if (itemDbPath == null || itemDbPath.isBlank()) {
            missing.add("--item-db");
        }
        if (outDirPath == null || outDirPath.isBlank()) {
            missing.add("--out");
        }
        if (!missing.isEmpty()) {
            err.println("缺少必填参数：" + String.join(", ", missing));
            printUsage(err);
            return 2;
        }

        long sinceMs;
        long untilMs;
        try {
            long[] window = resolveWindow(options, clock);
            sinceMs = window[0];
            untilMs = window[1];
        } catch (IllegalArgumentException e) {
            err.println("时间窗口参数错误：" + e.getMessage());
            printUsage(err);
            return 2;
        }

        Jdbc gmJdbc;
        Jdbc itemJdbc;
        try {
            gmJdbc = openJdbc(Path.of(gmDbPath), "GM 库");
            itemJdbc = openJdbc(Path.of(itemDbPath), "游戏服物品库");
        } catch (Exception e) {
            err.println("加载数据库配置失败：" + e.getMessage());
            return 2;
        }

        try {
            JdbcItemReconcileReader reader = new JdbcItemReconcileReader(gmJdbc, itemJdbc);
            ItemReconciler.Report report = reader.readAndReconcile(sinceMs, untilMs);
            ItemReconcileReportWriter.WrittenFiles written =
                    ItemReconcileReportWriter.write(Path.of(outDirPath), sinceMs, untilMs, report);

            out.print(ItemReconcileReportWriter.renderSummary(sinceMs, untilMs, report));
            out.println("报告已落盘：");
            out.println("  TSV: " + written.tsvPath());
            out.println("  TXT: " + written.summaryPath());
            return report.hasIssues() ? 1 : 0;
        } catch (Exception e) {
            err.println("执行对账失败：" + e.getMessage());
            return 2;
        }
    }

    static Map<String, String> parseArgs(String[] args) {
        Map<String, String> map = new LinkedHashMap<>();
        if (args == null) {
            return map;
        }
        for (String arg : args) {
            if (arg == null || !arg.startsWith("--") || !arg.contains("=")) {
                throw new IllegalArgumentException("参数必须采用 --key=value 形式：" + arg);
            }
            int eq = arg.indexOf('=');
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

    static long[] resolveWindow(Map<String, String> options, Clock clock) {
        boolean hasExplicit = options.containsKey("since-ms") || options.containsKey("until-ms");
        boolean hasMinutes = options.containsKey("window-minutes");
        if (hasExplicit && hasMinutes) {
            throw new IllegalArgumentException("--window-minutes 不能与 --since-ms/--until-ms 同时指定");
        }
        if (hasExplicit) {
            if (!options.containsKey("since-ms") || !options.containsKey("until-ms")) {
                throw new IllegalArgumentException("--since-ms 与 --until-ms 必须成对指定");
            }
            long since = parseLong(options.get("since-ms"), "--since-ms");
            long until = parseLong(options.get("until-ms"), "--until-ms");
            if (until < since) {
                throw new IllegalArgumentException("--until-ms(" + until + ") 不能小于 --since-ms(" + since + ")");
            }
            return new long[]{since, until};
        }
        long minutes = hasMinutes
                ? parseLong(options.get("window-minutes"), "--window-minutes")
                : DEFAULT_WINDOW_MINUTES;
        if (minutes <= 0) {
            throw new IllegalArgumentException("--window-minutes 必须为正整数：" + minutes);
        }
        long until = clock.millis();
        long since = until - Math.multiplyExact(minutes, 60_000L);
        return new long[]{since, until};
    }

    static Jdbc openJdbc(Path file, String label) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException(label + "配置文件不存在：" + file.toAbsolutePath().normalize());
        }
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        List<String> problems = new ArrayList<>();
        for (String key : properties.stringPropertyNames()) {
            if (!KNOWN_DB_KEYS.contains(key)) {
                problems.add("不认识的键「" + key + "」（已知键：" + String.join(" / ", KNOWN_DB_KEYS) + "）");
            }
        }
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        String driver = properties.getProperty("driver", "").trim();
        if (url == null || url.isBlank()) {
            problems.add("缺少必填键「url」");
        }
        if (user == null || user.isBlank()) {
            problems.add("缺少必填键「user」");
        }
        if (password == null) {
            problems.add("缺少必填键「password」（空口令请显式写 password=）");
        }
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(label + "配置无效（" + file.toAbsolutePath().normalize() + "）："
                    + String.join("；", problems));
        }
        if (!driver.isEmpty()) {
            try {
                Class.forName(driver);
            } catch (ClassNotFoundException e) {
                throw new IllegalStateException(label + "驱动类不在 classpath：" + driver, e);
            }
        }
        return new Jdbc(new DriverManagerDataSource(url.trim(), user.trim(), password));
    }

    private static long parseLong(String text, String flag) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(flag + " 必须是整数：" + text, e);
        }
    }

    private static void printUsage(PrintStream err) {
        err.println("用法：");
        err.println("  java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <classpath> "
                + ItemCrashWindowReconcileMain.class.getName());
        err.println("    --gm-db=<gm-db.properties>          GM 库连接配置（url/user/password/可选driver）");
        err.println("    --item-db=<item-db.properties>      游戏服物品库连接配置（url/user/password/可选driver）");
        err.println("    --out=<输出目录>                     落盘 reconcile.tsv 与 summary.txt");
        err.println("    [--window-minutes=60]               向前回溯分钟数（默认 60；与 since/until 互斥）");
        err.println("    [--since-ms=<ms> --until-ms=<ms>]   显式指定闭区间毫秒时间戳");
    }
}
