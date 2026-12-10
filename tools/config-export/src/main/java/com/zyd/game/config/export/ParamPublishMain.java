package com.zyd.game.config.export;

import com.zyd.game.config.params.ParamEntry;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>命令行入口</b>：把运营参数的快照变成一条只写 base 的 SQL，并打印遮蔽报告。
 *
 * <pre>
 * --env=&lt;dev|test|prod&gt;        必填
 * --version=&lt;批次号&gt;           必填，&gt;= 1
 * --current=&lt;params.jsonl&gt;     必填：本次参数快照
 * --previous=&lt;params.jsonl&gt;    可选：上一次导出写进库的快照（缺 = 库里还没有 base，全部算新增）
 * --overrides=&lt;overrides.jsonl&gt; 可选：GM 覆盖快照（缺 = 没有任何覆盖）
 * --out=&lt;文件.sql&gt;             可选：把 SQL 写到这里（缺 = 只打印报告，不落盘）
 * --now=&lt;epoch 毫秒&gt;           可选：生成时刻（默认取当前时刻；给它是为了复现同一份脚本）
 * --zone=&lt;Asia/Shanghai&gt;       可选：报告里时间的时区（默认取系统时区）
 * </pre>
 *
 * <p><b>为什么输出走 {@code System.out} 而不是日志框架</b>：这里的输出是<b>报告</b>（结论），
 * 不是排查线索 —— 它要被重定向到文件、贴进工单、交给界面显示。与 {@link ConfigExportMain} 同一条口径。
 *
 * <p><b>退出码</b>：0 = 成功（包括「没有变化」，那不算失败）；2 = 参数或读写失败。
 * 用 1 表示「没变化」会让流水线把一次正常发布判成失败。
 *
 * <p><b>并发</b>：一次进程一次调用，无共享状态。
 */
public final class ParamPublishMain {

    private ParamPublishMain() {
    }

    public static void main(String[] args) {
        PrintStream out = new PrintStream(System.out, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(System.err, true, StandardCharsets.UTF_8);
        int code = run(args, out, err);
        if (code != 0) {
            System.exit(code);
        }
    }

    /**
     * 可测试的入口。
     *
     * @param args 命令行参数
     * @param out  报告出口
     * @param err  错误出口
     * @return 退出码：0 成功 / 2 参数或读写失败
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        Map<String, String> options;
        try {
            options = parseOptions(args);
        } catch (IllegalArgumentException e) {
            err.println(e.getMessage());
            err.println(usage());
            return 2;
        }
        if (options.containsKey("help")) {
            out.println(usage());
            return 0;
        }

        for (String required : List.of("env", "version", "current")) {
            if (!options.containsKey(required)) {
                err.println("缺参数 --" + required);
                err.println(usage());
                return 2;
            }
        }

        String env = options.get("env");
        long version;
        try {
            version = Long.parseLong(options.get("version"));
        } catch (NumberFormatException e) {
            err.println("--version 必须是整数：" + options.get("version"));
            return 2;
        }
        long nowMs = System.currentTimeMillis();
        if (options.containsKey("now")) {
            try {
                nowMs = Long.parseLong(options.get("now"));
            } catch (NumberFormatException e) {
                err.println("--now 必须是 epoch 毫秒：" + options.get("now"));
                return 2;
            }
        }
        ZoneId zone;
        try {
            zone = options.containsKey("zone") ? ZoneId.of(options.get("zone")) : ZoneId.systemDefault();
        } catch (RuntimeException e) {
            err.println("--zone 不是合法时区：" + options.get("zone"));
            return 2;
        }

        List<ParamEntry> current;
        List<ParamEntry> previous;
        List<ParamOverride> overrides;
        try {
            current = ParamSnapshots.readParams(Path.of(options.get("current")));
            previous = options.containsKey("previous")
                    ? ParamSnapshots.readParams(Path.of(options.get("previous")))
                    : List.of();
            overrides = options.containsKey("overrides")
                    ? ParamSnapshots.readOverrides(Path.of(options.get("overrides")))
                    : List.of();
        } catch (IOException e) {
            err.println(e.getMessage());
            return 2;
        }

        ParamPublishPlan plan;
        try {
            plan = ParamPublishPlanner.plan(env, version, nowMs, zone, current, previous, overrides);
        } catch (IllegalArgumentException e) {
            err.println("参数快照有问题：" + e.getMessage());
            return 2;
        }

        out.println("环境 " + env + "，导出批次 " + version
                + "，本次快照 " + current.size() + " 条");
        out.println("变化 " + (plan.inserted() + plan.updated()) + " 条（新增 " + plan.inserted()
                + " / 修改 " + plan.updated() + "），未变 " + plan.unchanged() + " 条");
        if (!options.containsKey("previous")) {
            // 这一条必须说出来：没有上一份快照时，所有键都被算成「新增」，
            // 而这个计数会被读成「这次新增了这么多键」—— 前提不同，读数完全不同。
            out.println("注意：没有给 --previous，所以全部按「新增」统计（库里若已有 base，"
                    + "这些行其实是更新）");
        }
        if (plan.maskedLines().isEmpty()) {
            out.println("没有被 GM 覆盖遮蔽的键"
                    + (options.containsKey("overrides") ? "" : "（前提：没有给 --overrides，按「没有任何覆盖」处理）"));
        } else {
            out.println("其中 " + plan.maskedLines().size()
                    + " 个键当前被 GM 覆盖遮蔽（写进去也不会立刻生效）：");
            for (String line : plan.maskedLines()) {
                out.println("  " + line);
            }
        }

        if (!plan.hasChanges()) {
            out.println("没有变化，未生成 SQL");
            return 0;
        }
        if (!options.containsKey("out")) {
            out.println("（没有给 --out，SQL 未落盘）");
            out.println(plan.sql());
            return 0;
        }
        Path target = Path.of(options.get("out"));
        try {
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Files.writeString(target, plan.sql(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            err.println("写 SQL 失败：" + target + "：" + e.getMessage());
            return 2;
        }
        out.println("SQL 已写入 " + target.toAbsolutePath() + "（"
                + plan.sql().getBytes(StandardCharsets.UTF_8).length + " 字节）");
        return 0;
    }

    private static Map<String, String> parseOptions(String[] args) {
        Map<String, String> options = new HashMap<>();
        for (String arg : args) {
            if (arg.equals("--help") || arg.equals("-h")) {
                options.put("help", "");
                continue;
            }
            if (!arg.startsWith("--")) {
                throw new IllegalArgumentException("无法识别的参数：" + arg);
            }
            int eq = arg.indexOf('=');
            if (eq < 0) {
                throw new IllegalArgumentException("参数要写成 --key=value：" + arg);
            }
            options.put(arg.substring(2, eq), arg.substring(eq + 1));
        }
        return options;
    }

    private static String usage() {
        return """
                用法：ParamPublishMain --env=<dev|test|prod> --version=<批次号> --current=<params.jsonl>
                                       [--previous=<params.jsonl>] [--overrides=<overrides.jsonl>]
                                       [--out=<文件.sql>] [--now=<epoch 毫秒>] [--zone=<时区>]

                说明：生成只写 config_param 的增量 SQL（不直连库），并报告哪些键被 GM 覆盖遮蔽。
                      没有变化时不生成 SQL。
                """;
    }
}
