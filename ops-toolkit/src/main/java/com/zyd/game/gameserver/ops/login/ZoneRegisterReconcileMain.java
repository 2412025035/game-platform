package com.zyd.game.gameserver.ops.login;

import com.zyd.game.gameserver.ops.OpsEnv;
import com.zyd.game.gameserver.user.login.ZoneRegisterReconciler;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * <b>区服注册人数上限对账 / 修复</b>（资源库 {@code zone_register_counter} /
 * {@code zone_register_reservation}）。
 *
 * <p>默认 dry-run 只打印差异报告；加 {@code --apply} 才执行安全修复：
 * 合服计数累加（{@code zonemergerecord.FromZoneRIds → ToZoneRId}）、欠账上调到已计数预留下界、
 * 清理超时 PENDING 预留。只上调/合并计数，绝不下调（删除角色不释放名额）。
 *
 * <p><b>用法</b>（在 {@code game-platform} 目录，classpath 含 ops-toolkit 与 mainserver 依赖）：
 * <pre>
 *   java -cp "ops-toolkit\target\classes;..." com.zyd.game.gameserver.ops.login.ZoneRegisterReconcileMain \
 *        [--db-properties=platform-db.properties] [--apply] [--stale-minutes=10] [--report=out.txt]
 * </pre>
 * 不写 {@code --db-properties} 时读 {@code ops.properties} 的 {@code dbProperties}
 * 或工作目录下的 {@code platform-db.properties}。报告可落盘用于审计差异。
 *
 * <p>退出码：0 = 成功（含发现差异但未 apply）；2 = 参数/配置错误；1 = 执行失败。
 */
public final class ZoneRegisterReconcileMain {

    private ZoneRegisterReconcileMain() {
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
            Path dbProperties = options.dbProperties;
            if (dbProperties == null) {
                dbProperties = OpsEnv.dbProperties();
            }
            if (dbProperties == null) {
                throw new IllegalArgumentException(OpsEnv.hint("dbProperties", "--db-properties"));
            }
            Properties properties = loadProperties(dbProperties);
            String url = require(properties, "url", dbProperties);
            String user = require(properties, "user", dbProperties);
            String password = properties.getProperty("password", "");
            long staleMs = options.staleMinutes * 60_000L;
            if (staleMs <= 0) {
                throw new IllegalArgumentException("--stale-minutes 必须为正：" + options.staleMinutes);
            }
            System.out.println("dbProperties=" + dbProperties.toAbsolutePath().normalize());
            System.out.println("url=" + url);
            System.out.println("user=" + user);
            Jdbc jdbc = new Jdbc(new DriverManagerDataSource(url, user, password));
            ZoneRegisterReconciler reconciler = new ZoneRegisterReconciler(
                    jdbc, System::currentTimeMillis, staleMs);
            ZoneRegisterReconciler.Report report = reconciler.reconcile(options.apply);
            String text = report.toText();
            System.out.print(text);
            if (options.report != null) {
                Path reportPath = options.report.toAbsolutePath().normalize();
                Path parent = reportPath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(reportPath, text, StandardCharsets.UTF_8);
                System.out.println("report=" + reportPath);
            }
            if (!options.apply && report.hasActions()) {
                System.out.println("检测到差异；确认后加 --apply 执行修复（先备份 resource 库相关两张表）。");
            }
        } catch (IllegalArgumentException e) {
            System.err.println("参数/配置错误：" + e.getMessage());
            System.exit(2);
        } catch (Throwable t) {
            System.err.println("对账失败：" + t);
            t.printStackTrace();
            System.exit(1);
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
            throw new IllegalArgumentException("读不了 --db-properties 文件：" + normalized, e);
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
        System.err.println("用法：ZoneRegisterReconcileMain [--db-properties=<properties>] [--apply]"
                + " [--stale-minutes=10] [--report=<file>]");
        System.err.println("  默认 dry-run 只打印差异；--apply 才执行修复（合服累加 / 欠账上调 / 清理超时 PENDING）");
        System.err.println("  不写 --db-properties 时读 ops.properties 的 dbProperties 或工作目录 platform-db.properties");
    }

    private static final class Options {
        private Path dbProperties;
        private boolean apply;
        private long staleMinutes = 10L;
        private Path report;
        private boolean help;

        private static Options parse(String[] args) {
            Options options = new Options();
            for (String arg : args) {
                if ("--apply".equals(arg)) {
                    options.apply = true;
                } else if ("--help".equals(arg) || "-h".equals(arg)) {
                    options.help = true;
                } else if (arg.startsWith("--db-properties=")) {
                    options.dbProperties = Path.of(value(arg, "--db-properties="));
                } else if (arg.startsWith("--stale-minutes=")) {
                    options.staleMinutes = parsePositiveLong(value(arg, "--stale-minutes="),
                            "--stale-minutes");
                } else if (arg.startsWith("--report=")) {
                    options.report = Path.of(value(arg, "--report="));
                } else {
                    throw new IllegalArgumentException("未知参数：" + arg);
                }
            }
            return options;
        }

        private static String value(String arg, String prefix) {
            String value = arg.substring(prefix.length()).trim();
            if (value.isEmpty()) {
                throw new IllegalArgumentException(prefix + " 缺少值");
            }
            return value;
        }

        private static long parsePositiveLong(String text, String option) {
            try {
                long value = Long.parseLong(text);
                if (value <= 0) {
                    throw new IllegalArgumentException(option + " 必须为正整数：" + text);
                }
                return value;
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(option + " 不是整数：" + text);
            }
        }
    }
}
