package com.zyd.game.misc.item.retention;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.jdbc.JdbcProperties;
import com.zyd.game.misc.item.retention.ItemCommandRetentionStore.Row;

/**
 * <b>物品命令记录保留清理 CLI</b>：把「过保留期」的 {@code user_item_command} 行归档/删除。
 *
 * <h2>为什么必须清</h2>
 * 命令记录是判重的唯一依据，它会随命令无限增长。不清，表会一直长；
 * 清得太早，重试窗口内的旧命令会被当成新命令<b>重复执行</b>（重复发放）。
 * 所以保留天数没有默认值，由运营按重试/离线恢复窗口显式给出
 * （见 {@code reliable-delivery-design-2026-11-24.md} §3.3）。
 *
 * <h2>用法</h2>
 * <pre>{@code
 * java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp <classpath> \
 *   com.zyd.game.misc.item.retention.ItemCommandRetentionMain \
 *   --db=item-db.properties \
 *   --older-than-days=30 \
 *   --archive-dir=item-command-archive \
 *   --apply
 * }</pre>
 * 默认是 <b>dry-run</b>：只统计并打印，不删任何行。确认无误后加 {@code --apply}。
 *
 * <p><b>一次只清一个库</b>：{@code user_item_command} 在玩家分片 {@code user_z<originZoneId>} 里，
 * 所以要对每个分片各跑一次（{@code --db} 指向该分片）。
 *
 * <h2>退出码</h2>
 * <ul>
 *   <li>{@code 0}：成功（dry-run 或删除都算；删了 0 行也是成功）；</li>
 *   <li>{@code 2}：参数、配置文件、驱动或执行错误（错误信息在 stderr）。</li>
 * </ul>
 *
 * <h2>为什么直写 stdout/stderr</h2>
 * 本类是独立 CLI 入口，{@code misc} 模块刻意不绑定任何日志实现
 * （见 {@code MiscClasspathIsolationTest}），这里的输出就是给操作者与调度流水线看的结论出口。
 *
 * <h2>安全边界</h2>
 * <ul>
 *   <li>只删 {@code CreatedAtMs <= now - 保留天数} 的行，SQL 里再判一次；</li>
 *   <li>保留天数必须 &gt;= 1（见 {@link ItemCommandRetentionPolicy}）；</li>
 *   <li>归档模式下<b>先写盘并 flush，再删</b>；写盘失败则不删。</li>
 * </ul>
 */
public final class ItemCommandRetentionMain {

    private static final Set<String> KNOWN_ARGS = new LinkedHashSet<>(List.of(
            "db", "older-than-days", "limit", "apply", "archive-dir", "user-id", "now-ms"));

    private ItemCommandRetentionMain() {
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
            jdbc = JdbcProperties.open(Path.of(options.dbPath()), "物品库");
        } catch (Exception e) {
            err.println("加载数据库配置失败：" + e.getMessage());
            return 2;
        }
        return execute(options, new JdbcItemCommandRetentionStore(jdbc), effectiveNowMs, out, err);
    }

    /**
     * 与参数解析、数据库连接解耦的执行入口（用例注入替身仓储）。
     */
    static int execute(Options options, ItemCommandRetentionStore store, long nowMs,
                       PrintStream out, PrintStream err) {
        ItemCommandRetentionPolicy policy = options.policy();
        long cutoffMs = policy.cutoffMs(nowMs);
        try {
            long candidates = store.countEligible(cutoffMs, options.userId());
            out.println("物品命令记录保留清理（" + (options.apply() ? "执行删除" : "dry-run，不会删除") + "）");
            out.println("  当前时刻：" + nowMs);
            out.println("  删除条件：CreatedAtMs <= " + cutoffMs
                    + "（受理后再保留 " + policy.retentionDays() + " 天）"
                    + (options.userId() == null ? "" : "，仅用户 " + options.userId()));
            out.println("  候选：" + candidates + " 条");
            if (!options.apply()) {
                out.println("dry-run：没有删除任何行。确认无误后加 --apply 执行"
                        + "（建议同时给 --archive-dir 先归档）。");
                return 0;
            }
            long deleted = options.archiveDir() == null
                    ? deleteWithoutArchive(store, cutoffMs, options, out)
                    : archiveThenDelete(store, cutoffMs, options, nowMs, out);
            out.println("已删除 " + deleted + " 条。");
            return 0;
        } catch (Exception e) {
            err.println("执行失败：" + e.getMessage());
            return 2;
        }
    }

    private static long deleteWithoutArchive(ItemCommandRetentionStore store, long cutoffMs,
                                             Options options, PrintStream out) {
        long deleted = 0;
        while (true) {
            int batch = store.deleteEligibleBatch(cutoffMs, options.userId(), options.policy().batchSize());
            deleted += batch;
            if (batch < options.policy().batchSize()) {
                return deleted;
            }
            out.println("  已删除 " + deleted + " 条……");
        }
    }

    private static long archiveThenDelete(ItemCommandRetentionStore store, long cutoffMs,
                                          Options options, long nowMs, PrintStream out) throws IOException {
        long deleted = 0;
        try (ItemCommandRetentionArchive archive = ItemCommandRetentionArchive.open(options.archiveDir(), nowMs)) {
            while (true) {
                List<Row> batch = store.scanEligible(cutoffMs, options.userId(), options.policy().batchSize());
                if (batch.isEmpty()) {
                    break;
                }
                // 先落盘并 flush，再删：崩在中间时，文件里至少已经有「已经删掉的那些行」。
                archive.appendAll(batch);
                List<String> ids = batch.stream().map(Row::commandId).toList();
                int removed = store.deleteEligibleByCommandIds(cutoffMs, ids);
                deleted += removed;
                out.println("  归档 " + batch.size() + " 条 → 删除 " + removed
                        + " 条（累计 " + deleted + "）");
                if (removed == 0) {
                    out.println("  本批没有删掉任何行（可能被并发删除），停止以免空转。");
                    break;
                }
                if (batch.size() < options.policy().batchSize()) {
                    break;
                }
            }
            out.println("归档文件：" + archive.path());
        }
        return deleted;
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
                + ItemCommandRetentionMain.class.getName());
        err.println("    --db=<item-db.properties>      物品库连接配置（url/user/password/可选driver）");
        err.println("    --older-than-days=<n>         受理后再保留多少天才删（>= 1；必须覆盖重试窗口）");
        err.println("    [--apply]                     真正执行删除（缺省 dry-run，只统计）");
        err.println("    [--archive-dir=<目录>]        删除前把行写成 TSV（必须与 --apply 一起用）");
        err.println("    [--limit=<n>]                 每批条数（默认 "
                + ItemCommandRetentionPolicy.DEFAULT_BATCH_SIZE + "，上限 "
                + ItemCommandRetentionPolicy.MAX_BATCH_SIZE + "）");
        err.println("    [--user-id=<id>]              只清理该用户的命令记录");
        err.println("    [--now-ms=<ms>]               覆盖「当前时刻」（复现/演练用）");
    }

    /**
     * 解析后的参数（包内可见：用例直接构造它来测 {@link #execute}）。
     *
     * @param dbPath     物品库连接配置
     * @param policy     保留策略（构造时已完成取值校验）
     * @param apply      是否真正执行删除
     * @param archiveDir 归档目录；{@code null} = 不归档
     * @param userId     只清理该用户；{@code null} = 全部用户
     * @param nowMs      覆盖当前时刻；{@code null} = 用调用方给的时刻
     */
    record Options(String dbPath, ItemCommandRetentionPolicy policy, boolean apply,
                   Path archiveDir, Long userId, Long nowMs) {

        static Options parse(String[] args) {
            Map<String, String> raw = parseArgs(args);
            String dbPath = raw.get("db");
            if (dbPath == null || dbPath.isBlank()) {
                throw new IllegalArgumentException("缺少必填参数 --db");
            }
            String daysText = raw.get("older-than-days");
            if (daysText == null) {
                throw new IllegalArgumentException("缺少必填参数 --older-than-days（保留天数不设默认值："
                        + "默认值一旦猜错，清掉的就是重试还要用的判重依据）");
            }
            long days = parseLong(daysText, "--older-than-days");
            int batchSize = ItemCommandRetentionPolicy.DEFAULT_BATCH_SIZE;
            if (raw.containsKey("limit")) {
                long limit = parseLong(raw.get("limit"), "--limit");
                if (limit > Integer.MAX_VALUE) {
                    throw new IllegalArgumentException("--limit 过大：" + limit);
                }
                batchSize = (int) limit;
            }
            boolean apply = parseBoolean(raw.get("apply"), "--apply");
            Path archiveDir = null;
            if (raw.containsKey("archive-dir")) {
                String text = raw.get("archive-dir");
                if (text.isBlank()) {
                    throw new IllegalArgumentException("--archive-dir 不能为空");
                }
                archiveDir = Path.of(text);
            }
            if (archiveDir != null && !apply) {
                throw new IllegalArgumentException("--archive-dir 必须与 --apply 一起用："
                        + "本工具不做「只导出不删」的语义（要导出请用 SQL 查询）");
            }
            Long userId = null;
            if (raw.containsKey("user-id")) {
                userId = parseLong(raw.get("user-id"), "--user-id");
                if (userId <= 0) {
                    throw new IllegalArgumentException("--user-id 必须为正：" + userId);
                }
            }
            Long nowMs = null;
            if (raw.containsKey("now-ms")) {
                nowMs = parseLong(raw.get("now-ms"), "--now-ms");
                if (nowMs < 0) {
                    throw new IllegalArgumentException("--now-ms 不能为负：" + nowMs);
                }
            }
            ItemCommandRetentionPolicy policy = new ItemCommandRetentionPolicy(days, batchSize);
            return new Options(dbPath, policy, apply, archiveDir, userId, nowMs);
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
