package com.zyd.game.gameserver.risk.retention;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.JdbcProperties;

/**
 * <b>行为信号保留清理 CLI</b>：按 {@code ServerTsMs} 批量删除过期的 {@code risk_signal_log} 行。
 *
 * <h2>用法</h2>
 * <pre>{@code
 * java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <classpath> \
 *   com.zyd.game.gameserver.risk.retention.RiskSignalRetentionMain \
 *   --db=user-db.properties \
 *   --older-than-days=30 \
 *   --apply
 * }</pre>
 * 默认是 <b>dry-run</b>：只统计并打印候选行数，不删任何行。确认无误后加 {@code --apply}。
 *
 * <p><b>一次只清一个库</b>：{@code risk_signal_log} 在玩家分片 {@code user_z<originZoneId>} 里，
 * 所以要对每个分片各跑一次（{@code --db} 指向该分片），与 {@code MailRetentionMain} 一致。
 *
 * <h2>退出码</h2>
 * <ul>
 *   <li>{@code 0}：成功（dry-run 或删除都算；删了 0 行也是成功）；</li>
 *   <li>{@code 2}：参数、配置文件、驱动或执行错误（错误信息在 stderr）。</li>
 * </ul>
 * 「发现有候选」是正常状态，不让调度器把一次成功的清理判成失败。
 *
 * <h2>为什么直写 stdout/stderr</h2>
 * 独立 CLI 入口：{@code misc} 模块刻意不绑定日志实现，这里的输出就是给操作者与调度流水线看的结论出口。
 *
 * <h2>安全边界</h2>
 * <ul>
 *   <li>只删 {@code ServerTsMs <= now - 保留天数} 的行，SQL 里再判一次；</li>
 *   <li>保留天数必须 &gt;= 1（见 {@link RiskSignalRetentionPolicy}）；</li>
 *   <li>不提供归档：明细量大且可重新采集；确需留证据请先用 SQL 导出。</li>
 * </ul>
 */
public final class RiskSignalRetentionMain {

    private static final Set<String> KNOWN_ARGS = new LinkedHashSet<>(List.of(
            "db", "older-than-days", "limit", "apply", "now-ms"));

    private RiskSignalRetentionMain() {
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
     * @return 退出码（0 成功 / 2 参数或执行错误）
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
        Jdbc jdbc;
        try {
            jdbc = JdbcProperties.open(Path.of(options.dbPath()), "玩家库");
        } catch (Exception e) {
            err.println("加载数据库配置失败：" + e.getMessage());
            return 2;
        }
        return execute(options, new JdbcRiskSignalRetentionStore(jdbc), effectiveNowMs, out, err);
    }

    /**
     * 与参数解析、数据库连接解耦的执行入口（用例注入替身仓储）。
     */
    static int execute(Options options, RiskSignalRetentionStore store, long nowMs,
                       PrintStream out, PrintStream err) {
        RiskSignalRetentionPolicy policy = options.policy();
        long cutoffMs = policy.cutoffMs(nowMs);
        try {
            long candidates = store.countEligible(cutoffMs);
            out.println("行为信号保留清理（" + (options.apply() ? "执行删除" : "dry-run，不会删除") + "）");
            out.println("  当前时刻：" + nowMs);
            out.println("  删除条件：ServerTsMs <= " + cutoffMs
                    + "（保留最近 " + policy.retentionDays() + " 天）");
            out.println("  候选：" + candidates + " 行");
            if (!options.apply()) {
                out.println("dry-run：没有删除任何行。确认无误后加 --apply 执行。");
                return 0;
            }
            long deleted = 0;
            while (true) {
                int batch = store.deleteEligibleBatch(cutoffMs, policy.batchSize());
                deleted += batch;
                if (batch < policy.batchSize()) {
                    break;
                }
                out.println("  已删除 " + deleted + " 行……");
            }
            out.println("已删除 " + deleted + " 行。");
            return 0;
        } catch (Exception e) {
            err.println("执行失败：" + e.getMessage());
            return 2;
        }
    }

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

    private static void printUsage(PrintStream err) {
        err.println("用法：");
        err.println("  java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <classpath> "
                + RiskSignalRetentionMain.class.getName());
        err.println("    --db=<user-db.properties>      玩家库连接配置（url/user/password/可选driver）");
        err.println("    --older-than-days=<n>          保留最近 n 天（>= 1）");
        err.println("    [--apply]                      真正执行删除（缺省 dry-run，只统计）");
        err.println("    [--limit=<n>]                  每批条数（默认 "
                + RiskSignalRetentionPolicy.DEFAULT_BATCH_SIZE
                + "，上限 " + RiskSignalRetentionPolicy.MAX_BATCH_SIZE + "）");
        err.println("    [--now-ms=<ms>]                覆盖「当前时刻」（复现/演练用）");
    }

    /**
     * 解析后的参数（包内可见：用例直接构造它来测 {@link #execute}）。
     *
     * @param dbPath 玩家库连接配置
     * @param policy 保留策略（构造时已完成取值校验）
     * @param apply  是否真正执行删除
     * @param nowMs  覆盖当前时刻；{@code null} = 用调用方给的时刻
     */
    record Options(String dbPath, RiskSignalRetentionPolicy policy, boolean apply, Long nowMs) {

        static Options parse(String[] args) {
            Map<String, String> raw = parseArgs(args);
            String dbPath = raw.get("db");
            if (dbPath == null || dbPath.isBlank()) {
                throw new IllegalArgumentException("缺少必填参数 --db");
            }
            long days = RiskSignalRetentionPolicy.DEFAULT_RETENTION_DAYS;
            if (raw.containsKey("older-than-days")) {
                days = parseLong(raw.get("older-than-days"), "--older-than-days");
            }
            int batchSize = RiskSignalRetentionPolicy.DEFAULT_BATCH_SIZE;
            if (raw.containsKey("limit")) {
                long limit = parseLong(raw.get("limit"), "--limit");
                if (limit > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("--limit 过大：" + limit);
                }
                batchSize = (int) limit;
            }
            boolean apply = parseBoolean(raw.get("apply"), "--apply");
            Long nowMs = null;
            if (raw.containsKey("now-ms")) {
                nowMs = parseLong(raw.get("now-ms"), "--now-ms");
                if (nowMs < 0) {
                    throw new IllegalArgumentException("--now-ms 不能为负：" + nowMs);
                }
            }
            return new Options(dbPath, new RiskSignalRetentionPolicy(days, batchSize), apply, nowMs);
        }

        private static boolean parseBoolean(String text, String flag) {
            if (text == null || text.isBlank()) {
                return false;
            }
            if ("true".equalsIgnoreCase(text)) {
                return true;
            }
            if ("false".equalsIgnoreCase(text)) {
                return false;
            }
            throw new IllegalArgumentException(flag + " 只接受 true / false：" + text);
        }
    }
}
