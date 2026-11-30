package com.zyd.game.config.export;

import com.zyd.game.config.schema.ConfigProblem;
import com.zyd.game.config.schema.DescriptorParser;
import com.zyd.game.config.schema.TableDescriptor;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>命令行入口</b>：校验一个工作簿，可选打印某个 Sheet 的预览。
 *
 * <pre>
 * --descriptor=&lt;描述符.xml&gt;   必填
 * --workbook=&lt;xlsx&gt;           可选，覆盖描述符里的 workbook
 * --preview=&lt;Sheet 名&gt;        可选，打印这个 Sheet 的前 N 行
 * --preview-rows=20            可选，默认 20
 * </pre>
 *
 * <p><b>为什么直接写 {@code System.out}</b>：这里的输出是<b>报告</b>，不是日志 ——
 * 它是给人看的结果（问题清单、预览表），要被重定向到文件或交给界面显示。
 * 仓库里禁止的是用 {@code System.out.println} 打<b>排查线索</b>（那会绕过日志框架的级别与格式）。
 * 本类不记录任何运行过程信息，只输出结论。
 *
 * <p><b>退出码</b>：0 = 通过；1 = 有问题；2 = 参数或读取失败。CI 与脚本按退出码判断。
 *
 * <p><b>并发</b>：一次进程一次调用，无共享状态。
 */
public final class ConfigExportMain {

    private ConfigExportMain() {
    }

    public static void main(String[] args) {
        // POI 依赖 log4j-api，而本工具不带 log4j-core。缺实现时 log4j 会在启动往 stderr
        // 打一行 "ERROR StatusLogger Log4j2 could not find a logging implementation"，
        // 那行噪音会被误当成「工具报错」。实测（2026-11-26）：
        //   -Dlog4j2.StatusLogger.level=OFF            仍打（152 字节）
        //   -Dlog4j2.status.logger.level=OFF           仍打（152 字节）
        //   -Dlog4j2.loggerContextFactory=...SimpleLoggerContextFactory  不打了（0 字节）
        // 原因：那行消息来自「找不到 Provider」这个判断本身，只有显式指定工厂才跳过它。
        // 必须在任何 POI 类被加载之前设置 —— main 的第一行。
        System.setProperty("log4j2.loggerContextFactory",
                "org.apache.logging.log4j.simple.SimpleLoggerContextFactory");

        // 报告固定按 UTF-8 输出：控制台/管道/CI 的默认编码各不相同，
        // 而这份输出要能直接落盘、直接贴进工单。用 PrintStream 包一层而不是靠
        // -Dstdout.encoding，是为了让调用方不必记住那个参数。
        PrintStream out = new PrintStream(System.out, true, java.nio.charset.StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(System.err, true, java.nio.charset.StandardCharsets.UTF_8);
        int code = run(args, out, err);
        if (code != 0) {
            System.exit(code);
        }
    }

    /**
     * 可测试的入口。
     *
     * @param args   命令行参数
     * @param out    报告出口
     * @param err    错误出口（参数错误、读文件失败）
     * @return 退出码：0 通过 / 1 有问题 / 2 失败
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

        String descriptorText = options.get("descriptor");
        if (descriptorText == null) {
            err.println("缺少 --descriptor=<描述符.xml>");
            err.println(usage());
            return 2;
        }

        ConfigChecker.Result result;
        try {
            Path descriptorFile = Path.of(descriptorText);
            SheetSource source = new XlsxSheetSource();
            if (options.containsKey("workbook")) {
                TableDescriptor table = DescriptorParser.parse(descriptorFile);
                result = ConfigChecker.check(table, Path.of(options.get("workbook")), source);
            } else {
                result = ConfigChecker.check(descriptorFile, source);
            }
        } catch (IOException | IllegalArgumentException e) {
            err.println("读取失败：" + e.getMessage());
            return 2;
        }

        out.println("描述符：" + descriptorText
                + (result.table().workbook() == null ? "" : "  工作簿：" + result.table().workbook()));
        if (!result.skippedSheets().isEmpty()) {
            out.println("跳过（没有声明）：" + String.join("、", result.skippedSheets()));
        }

        if (options.containsKey("preview")) {
            String sheetName = options.get("preview");
            SheetGrid grid = result.grid(sheetName);
            if (grid == null) {
                err.println("没有这个 Sheet：「" + sheetName + "」");
                return 2;
            }
            int rows = intOption(options, "preview-rows", 20);
            out.println();
            out.print(SheetPreview.render(grid, rows));
            out.println();
        }

        List<ConfigProblem> errors = result.errors();
        List<ConfigProblem> warnings = result.warnings();

        if (!errors.isEmpty()) {
            out.println("错误 " + errors.size() + " 条"
                    + (options.containsKey("out") ? "（有错误，未导出）" : "") + "：");
            int index = 1;
            for (ConfigProblem problem : errors) {
                out.println("  " + index + ". " + problem.format());
                index++;
            }
            return 1;
        }
        if (!warnings.isEmpty()) {
            out.println("警告 " + warnings.size() + " 条（不拦导出）：");
            int index = 1;
            for (ConfigProblem problem : warnings) {
                out.println("  " + index + ". " + problem.format());
                index++;
            }
        }
        out.println("通过：0 条错误" + (warnings.isEmpty() ? "" : "，" + warnings.size() + " 条警告"));

        if (options.containsKey("out")) {
            Path outDir = Path.of(options.get("out"));
            ConfigExporter.Result exported;
            try {
                exported = ConfigExporter.export(result, outDir);
            } catch (IOException | IllegalStateException e) {
                err.println("导出失败：" + e.getMessage());
                return 2;
            }
            out.println("导出到 " + outDir.toAbsolutePath().normalize() + "：");
            for (ManifestWriter.Entry entry : exported.entries()) {
                out.println("  " + entry.file() + "  " + entry.rows() + " 行  sha256="
                        + entry.sha256().substring(0, 12) + "…");
            }
            out.println("清单：" + exported.manifest().getFileName());
        }
        return 0;
    }

    private static Map<String, String> parseOptions(String[] args) {
        Map<String, String> options = new LinkedHashMap<>();
        List<String> unknown = new ArrayList<>();
        for (String arg : args) {
            if ("--help".equals(arg) || "-h".equals(arg)) {
                options.put("help", "true");
                continue;
            }
            if (!arg.startsWith("--") || !arg.contains("=")) {
                unknown.add(arg);
                continue;
            }
            int at = arg.indexOf('=');
            String key = arg.substring(2, at).trim();
            String value = arg.substring(at + 1).trim();
            if (key.isEmpty()) {
                unknown.add(arg);
                continue;
            }
            options.put(key, value);
        }
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("不认识的参数：" + unknown
                    + "（参数必须写成 --key=value）");
        }
        return options;
    }

    private static int intOption(Map<String, String> options, String key, int defaultValue) {
        String text = options.get(key);
        if (text == null) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("--" + key + " 必须是整数（实际「" + text + "」）");
        }
    }

    private static String usage() {
        return """
                用法：
                  java -cp <classpath> com.zyd.game.config.export.ConfigExportMain --descriptor=<描述符.xml> [选项]

                选项：
                  --descriptor=<文件>   描述符 XML（必填）
                  --workbook=<文件>     覆盖描述符里的 workbook 属性
                  --out=<目录>          校验通过后导出 <表名>.jsonl 与 manifest.jsonl
                  --preview=<Sheet 名>  打印这个 Sheet 的前若干行
                  --preview-rows=<N>    预览行数，默认 20
                  --help                显示本说明

                退出码：0 通过 / 1 有问题 / 2 参数或读取失败""";
    }
}
