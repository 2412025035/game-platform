package com.zyd.game.windowbench;

import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 运行留底：把一次基准运行的全部现场写进磁盘。
 * <p>
 * 为什么必须有它：窗口结论是配置决策的依据，只打印到控制台的话，会话结束就没了，
 * 既无法回看"当时是什么参数、什么机器、结论的前提是什么"，也无法跨版本对比趋势。
 * <p>
 * 每次运行生成一个目录，内容如下：
 * <pre>
 * platform-results/2026-09-16_153000-sweep/
 *     meta.txt        运行元信息（时间、命令、参数、机器、JVM、日志设施）
 *     report.txt      完整控制台输出（stdout + stderr 的副本）
 *     report.html     给人看的自包含报告（指标逐列注解 + 结论 + 适用前提 + 词典 + 跨运行趋势）
 *     results.tsv     每行一个窗口/场景的机器可读记录（首行表头，便于排序、画曲线、跨次合并）
 *     steps.tsv       流程事件（阶段、停顿、run 开始、断言通过/失败；首行表头）
 *     conclusion.txt  结论与建议（含适用前提与已知局限）
 * </pre>
 * 前四个文件在 {@link #start} 时<b>一次性建出</b>（表也带表头），所以"目录里少文件"只有一种含义：
 * 运行被中断。{@code conclusion.txt} 与 {@code report.html} 例外 —— 它们代表"得出了结论/收尾完成"，
 * 没跑到那一步就不该有（{@code report.html} 在 {@link #close} 时生成，因此<b>硬退出
 * （{@code System.exit}）之前的正常结束都会有它</b>）。
 * <p>
 * 另外维护一个跨运行的汇总文件 {@code platform-results/history.tsv}：
 * 每次运行追加一行摘要，用来观察"换了配置/换了版本之后容量怎么变"。
 * <p>
 * 实现方式是把 {@link System#out} 换成"双写"流（控制台 + 文件），因此<b>不需要在每个打印点埋点</b> ——
 * 子进程的输出也会经由父进程 stdout 落到同一份 report.txt 里。
 * <p>
 * 留底与 {@code report.html} 的输入关系：本类在 {@link #record} / {@link #recordRow} /
 * {@link #recordStep} / {@link #recordText} / {@link #writeConclusion} 里<b>顺手攒下同一份数据</b>，
 * 收尾时交给 {@link HtmlReport} 渲染。之所以不让 HTML 去反向解析 {@code report.txt}：
 * 文本一旦被解析就变成了"猜"，而这里是原始值。
 */
public final class RunRecorder implements AutoCloseable {

    private static final DateTimeFormatter DIR_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss", Locale.ROOT);
    private static final DateTimeFormatter HUMAN_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

    /**
     * 结果汇总表表头（TSV，便于贴进表格工具）。
     * <p>
     * {@code profile} / {@code adapter} 两列是后补的：只有 {@code window/actors/messages} 的话，
     * 跨运行看这张表根本分不清每一行测的是<b>什么负载</b> —— 同样的窗口 512、同样的 actor 数，
     * "NORMAL + 内置模拟负载"和"CRITICAL + 真实业务适配器"的数字完全不是一回事，
     * 而负载身份过去只写在 per-run 的 {@code meta.txt} 里。
     */
    private static final String HISTORY_HEADER = String.join("\t",
            "timestamp", "command", "profile", "adapter",
            "window", "actors", "messages", "completed", "rejected",
            "throughput", "e2eP50ms", "e2eP99ms", "peakRunning", "cpuPercent", "note");

    /**
     * {@code steps.tsv} 的表头。列与 {@link #recordStep} 写出的行一一对应（最后两列可空）。
     */
    private static final String STEPS_HEADER = String.join("\t",
            "时间", "类型", "标签", "详情", "附加");

    private final Path directory;
    private final String command;
    private final String startedAt;
    private final PrintStream originalOut;
    private final PrintStream originalErr;
    private final PrintStream fileStream;
    private final List<String> banner;
    private final String[] args;
    private Path resultsTsv;
    private boolean historyHeaderWritten;

    /** {@code report.html} 的输入：Actor 测量行（按提交顺序）。 */
    private final List<HtmlReport.Row> actorRows = new ArrayList<>();
    /** 通用表的表头与数据行（舰队压测），按表名分开放。 */
    private final Map<String, String> tableHeaders = new LinkedHashMap<>();
    private final Map<String, List<String>> tableRows = new LinkedHashMap<>();
    /** 已渲染的文本块（舰队/场景的详细结果）。 */
    private final List<HtmlReport.Text> texts = new ArrayList<>();
    /** 流程事件（与 steps.tsv 同源）。 */
    private final List<HtmlReport.Step> steps = new ArrayList<>();
    private String conclusion;
    private List<String> preconditions = List.of();

    private RunRecorder(Path directory, String command, String startedAt, PrintStream originalOut,
                        PrintStream originalErr, PrintStream fileStream, String[] args, List<String> banner) {
        this.directory = directory;
        this.command = command;
        this.startedAt = startedAt;
        this.originalOut = originalOut;
        this.originalErr = originalErr;
        this.fileStream = fileStream;
        this.args = args == null ? new String[0] : args.clone();
        this.banner = banner == null ? List.of() : List.copyOf(banner);
    }

    /**
     * 开始记录：建目录、接管 stdout/stderr、写运行元信息。
     *
     * @param command     子命令名（进目录名与汇总表）
     * @param resultsRoot 留底根目录
     * @param args        原始命令行参数（原样记录，便于复现）
     * @param banner      额外要记到 meta 的信息（例如 classpath 条目数）
     */
    public static RunRecorder start(String command, Path resultsRoot, String[] args, List<String> banner)
            throws IOException {
        Files.createDirectories(resultsRoot);
        String stamp = LocalDateTime.now().format(DIR_STAMP);
        Path directory = resultsRoot.resolve(stamp + "-" + command);
        Files.createDirectories(directory);

        PrintStream console = System.out;
        PrintStream consoleErr = System.err;
        OutputStream fileOut = Files.newOutputStream(directory.resolve("report.txt"),
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        PrintStream tee = new PrintStream(new TeeOutputStream(console, fileOut), true, StandardCharsets.UTF_8);
        // 注意参数顺序：前两个是"要恢复回去的真流"，第三个是"要关掉的 tee"。
        // 这里过去传的是 (tee, console, tee)，于是 close() 把 System.out 设回 tee（往已关闭的文件写）、
        // 把 System.err 设成旧的 System.out，而捕获的 consoleErr 根本没用上 —— 一轮跑完之后的输出
        // 就再也落不进 report.txt，stderr 也被错误重定向。
        RunRecorder recorder = new RunRecorder(directory, command,
                LocalDateTime.now().format(HUMAN_STAMP), console, consoleErr, tee, args, banner);
        System.setOut(tee);
        System.setErr(tee);
        recorder.resultsTsv = directory.resolve("results.tsv");
        recorder.ensureRunFiles();
        recorder.writeMeta();
        recorder.writeHistoryHeaderIfNeeded();
        return recorder;
    }

    /**
     * 把本次运行"必然存在"的留底文件一次性建出来（带表头）。
     * <p>
     * 为什么要提前建而不是等第一次写：{@code steps.tsv} 过去是惰性创建的，于是模式 1/2 的运行目录里
     * <b>没有这个文件</b>，而 {@code meta.txt} 末尾却写着"同目录文件：… / steps.tsv / …" ——
     * 留底自相矛盾，看的人无法区分"这一步没有流程事件"和"文件根本没生成"。
     * 现在目录一建好，{@code results.tsv} 与 {@code steps.tsv} 就带着表头存在（哪怕一行数据都没有），
     * 所以"缺文件"从此只有一种含义：运行被中断。
     * <p>
     * 注意 {@code conclusion.txt} 不在这里建：它代表"得出了结论"，没跑完就不该有。
     */
    private void ensureRunFiles() {
        createWithHeaderIfAbsent(resultsTsv, HISTORY_HEADER);
        createWithHeaderIfAbsent(directory.resolve("steps.tsv"), STEPS_HEADER);
    }

    private void createWithHeaderIfAbsent(Path file, String header) {
        if (Files.isRegularFile(file)) {
            return;
        }
        appendLine(file, header);
    }

    /**
     * 本次运行目录。
     */
    public Path directory() {
        return directory;
    }

    /**
     * 记录一个窗口/场景的结果（追加到 results.tsv，并同步追加到跨运行的 history.tsv）。
     *
     * @param profile 被测档位名（例如 {@code NORMAL} / {@code CRITICAL}）—— 跨运行对比必须知道这一行测的是谁
     * @param adapter 负载来源（真实业务适配器类名，或"内置模拟负载"）
     */
    public void record(BenchResult result, String note, String profile, String adapter) {
        String row = String.join("\t",
                startedAt,
                command,
                blankIfNull(profile),
                blankIfNull(adapter),
                String.valueOf(result.window()),
                String.valueOf(result.actors()),
                String.valueOf(result.messages()),
                String.valueOf(result.completed()),
                String.valueOf(result.rejected()),
                fmt(result.throughputPerSec()),
                String.valueOf(result.e2eP50Ms()),
                String.valueOf(result.e2eP99Ms()),
                String.valueOf(result.peakRunning()),
                fmt(result.processCpuMaxPercent()),
                note == null ? "" : note);
        appendLine(resultsTsv, row);
        Path history = directory.getParent().resolve("history.tsv");
        appendLine(history, row);
        actorRows.add(new HtmlReport.Row(note, profile, adapter, result));
    }

    private static String blankIfNull(String value) {
        return value == null ? "" : value;
    }

    /**
     * 记录一个<b>非结果</b>的步骤（阶段标记、停顿、断言、步骤开始），写进 {@code steps.tsv}。
     * <p>
     * 为什么单独一份文件：{@code results.tsv} 的每行都是"一次测量的数字"，
     * 混进流程事件会让它没法直接拿去排序/画图。流程事件放这里，
     * 复盘时能看出"第 3 步停顿了 10 秒之后数字才好"这类因果关系。
     *
     * @param kind   事件类型（phase / run-start / pause / assert-pass / assert-fail 等）
     * @param label  该事件的标签（步骤名 / 断言文本）
     * @param detail 细节（失败原因等），可为空
     * @param extra  该步骤的附加键值（例如 run 的选项），可为空
     */
    public void recordStep(String kind, String label, String detail, Map<String, String> extra) {
        StringBuilder sb = new StringBuilder();
        sb.append(startedAt).append('\t').append(kind).append('\t').append(label).append('\t')
                .append(detail == null ? "" : detail);
        if (extra != null && !extra.isEmpty()) {
            sb.append('\t').append(extra.toString());
        }
        appendLine(directory.resolve("steps.tsv"), sb.toString());
        steps.add(new HtmlReport.Step(startedAt, kind, label, detail == null ? "" : detail));
    }

    /**
     * 记一段<b>已渲染好</b>的文本块，只进 {@code report.html}（不落盘成单独文件）。
     * <p>
     * 用途：舰队/场景模式的详细结果是"分节 + 对齐"的排版（承载、延迟、失败与代价），
     * 排版本身就是信息。把它解析成字段再重排等于让压测端猜服务端的意思，
     * 所以这里原样保留，只在 HTML 里套一层可折叠的容器。
     * <p>
     * 注意：这些块已经通过 {@link Report} 打到控制台（因此也进了 {@code report.txt}），
     * 本方法只是让 {@code report.html} 也能看到 —— 不要在 {@link Report} 之外再打印一遍。
     *
     * @param title 块标题（HTML 里用它做折叠标题）
     * @param text  正文（保留换行）
     */
    public void recordText(String title, String text) {
        if (text == null || text.isBlank()) {
            return;
        }
        texts.add(new HtmlReport.Text(title, text));
    }

    /**
     * 记录一行<b>通用表格</b>数据（目前用于舰队压测）。
     * <p>
     * 为什么不复用 {@link #record}：那个方法的列是"窗口/actor 数/消息数"这套 Actor 窗口语义，
     * 舰队压测的列是"玩家数/吞吐/分位延迟/超时/断连"。硬写入同一张表会让两类压测
     * 互相污染（列含义不同、量纲不同、能否求平均也不同）。
     * <p>
     * 落两个地方：
     * <ul>
     *   <li>本次运行目录下的 {@code <table>.tsv}：这一轮的所有测量行；</li>
     *   <li>结果根目录下的 {@code <table>-history.tsv}：跨轮次追加，便于看"玩家数往上加时
     *       吞吐和延迟怎么变"这条曲线。</li>
     * </ul>
     *
     * @param table  表名（例如 {@code fleet}）
     * @param header 表头；只在历史表首次创建时写入
     * @param line   数据行（制表符分隔，列数需与表头一致）
     */
    public void recordRow(String table, String header, String line) {
        Path perRun = directory.resolve(table + ".tsv");
        // 每轮的表也带上表头：与 results.tsv 一致，使"单个目录内的表"自描述，
        // 不用回头翻代码才知道哪一列是什么。
        createWithHeaderIfAbsent(perRun, header);
        appendLine(perRun, line);
        Path history = directory.getParent().resolve(table + "-history.tsv");
        if (!Files.isRegularFile(history)) {
            appendLine(history, header);
        }
        appendLine(history, line);
        tableHeaders.putIfAbsent(table, header);
        tableRows.computeIfAbsent(table, key -> new ArrayList<>()).add(line);
    }

    /**
     * 写结论文件：把结论段落与"适用前提"分开记录，避免数字被脱离上下文引用。
     * <p>
     * 同时把这两段存下来供 {@code report.html} 复用（HTML 里它们是最该被看见的一节）。
     */
    public void writeConclusion(String conclusion, List<String> preconditions) {
        this.conclusion = conclusion;
        this.preconditions = preconditions == null ? List.of() : List.copyOf(preconditions);
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(command).append(" @ ").append(startedAt).append(System.lineSeparator());
        sb.append(System.lineSeparator());
        sb.append(conclusion).append(System.lineSeparator());
        if (preconditions != null && !preconditions.isEmpty()) {
            sb.append(System.lineSeparator()).append("## 适用前提与已知局限").append(System.lineSeparator());
            for (String line : preconditions) {
                sb.append("- ").append(line).append(System.lineSeparator());
            }
        }
        try {
            Files.writeString(directory.resolve("conclusion.txt"), sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            originalErr.println("[recorder] 写 conclusion.txt 失败: " + e.getMessage());
        }
    }

    /**
     * 结束记录：写 {@code report.html}、排空日志，再恢复 stdout/stderr。
     * <p>
     * 顺序是有意的：
     * <ol>
     *   <li><b>先</b>写 HTML 并把路径打到当前 stdout（此时还是 tee，所以这行会进 report.txt）——
     *       报告末尾留下"报告在哪"的指针，翻留底时不用猜文件名；</li>
     *   <li><b>再</b>{@link BenchLog#drain}：日志是异步的，不等它就会出现在收尾行之后，
     *       或者随 JVM 退出被丢掉（表现为"日志里有这句，report.txt 里没有"）；</li>
     *   <li><b>最后</b>恢复流并关文件。反过来做的话，HTML 路径会打到控制台但漏在 report.txt 外面。</li>
     * </ol>
     */
    @Override
    public void close() {
        writeHtmlReport();
        BenchLog.drain(500L);
        System.setOut(originalOut);
        System.setErr(originalErr);
        fileStream.flush();
        fileStream.close();
    }

    /**
     * 渲染 {@code report.html} 并报告路径。失败不抛异常（留底已在别处落下），但必须可见。
     */
    private void writeHtmlReport() {
        try {
            Path html = HtmlReport.write(directory, snapshot());
            Report.line("HTML 报告     : " + html.toAbsolutePath());
        } catch (IOException | RuntimeException e) {
            // 用真 stderr：report.txt 可能正是写不进去的那个文件。
            originalErr.println("[recorder] 写 report.html 失败（留底文本仍在）: "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * 组装 {@link HtmlReport} 的输入快照。
     */
    private HtmlReport.Run snapshot() {
        List<HtmlReport.Table> tables = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : tableRows.entrySet()) {
            tables.add(new HtmlReport.Table(entry.getKey(), tableHeaders.get(entry.getKey()),
                    List.copyOf(entry.getValue())));
        }
        List<String> history = readLines(directory.getParent().resolve("history.tsv"));
        List<String> historyHeader = history.isEmpty() ? List.of() : List.of(history.get(0).split("\t", -1));
        List<String> historyRows = history.isEmpty() ? List.of() : List.copyOf(history.subList(1, history.size()));
        Map<String, List<String>> tableHistory = new LinkedHashMap<>();
        for (String table : tableRows.keySet()) {
            List<String> lines = readLines(directory.getParent().resolve(table + "-history.tsv"));
            tableHistory.put(table, lines.isEmpty() ? List.of()
                    : List.copyOf(lines.subList(1, lines.size())));
        }
        return new HtmlReport.Run(command, startedAt, metaLines(), List.copyOf(actorRows), tables,
                List.copyOf(texts), List.copyOf(steps), conclusion, preconditions,
                historyHeader, historyRows, tableHistory);
    }

    /**
     * 读一个可能不存在的文本文件（按行）。读不到只记诊断日志：趋势是"锦上添花"的一节，
     * 不该因为它把整份报告搞失败 —— 但也绝不能静默（否则报告里少一节没人知道为什么）。
     */
    private List<String> readLines(Path file) {
        try {
            return Files.isRegularFile(file) ? Files.readAllLines(file, StandardCharsets.UTF_8) : List.of();
        } catch (IOException e) {
            BenchLog.of(RunRecorder.class).warn("读历史表失败，跨运行趋势会缺一节: {} —— {}",
                    file, e.getMessage());
            return List.of();
        }
    }

    /**
     * 写运行元信息。
     * <p>
     * 内容由 {@link #metaLines()} 唯一产出：{@code meta.txt} 与 {@code report.html} 的"运行元信息"
     * 一节读的是同一份行 —— 两边各写一遍的话，迟早出现"文件里有的字段 HTML 里没有"。
     */
    private void writeMeta() {
        StringBuilder sb = new StringBuilder();
        for (String line : metaLines()) {
            sb.append(line).append(System.lineSeparator());
        }
        sb.append(System.lineSeparator())
                .append("同目录文件：meta.txt（本文件）/ report.txt（完整输出）/ ")
                .append("results.tsv（每次测量一行，带表头）/ steps.tsv（流程事件，带表头）；")
                .append("另有 conclusion.txt（跑到写结论那一步才有）与 report.html（收尾时生成）")
                .append(System.lineSeparator());
        try {
            Files.writeString(directory.resolve("meta.txt"), sb.toString(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            originalErr.println("[recorder] 写 meta.txt 失败: " + e.getMessage());
        }
    }

    /**
     * 元信息行（一行一条）。
     * <p>
     * 日志设施的实际状态（同步/异步）必须写进去：它是"日志是否可能丢行"的唯一线索，
     * 而丢行会直接影响"这条失败原因当时真的没出现"这类判断。
     */
    private List<String> metaLines() {
        List<String> lines = new ArrayList<>();
        lines.add("时间      : " + startedAt);
        lines.add("命令      : " + command);
        lines.add("参数      : " + String.join(" ", args));
        lines.add("工作目录  : " + Path.of("").toAbsolutePath());
        lines.add("核数      : " + Runtime.getRuntime().availableProcessors());
        lines.add("JVM       : " + System.getProperty("java.vm.name")
                + ' ' + System.getProperty("java.version"));
        lines.add("虚拟线程并行度 : "
                + System.getProperty("jdk.virtualThreadScheduler.parallelism", "(默认 = 核数)"));
        lines.add("OS        : " + System.getProperty("os.name")
                + ' ' + System.getProperty("os.version")
                + ' ' + System.getProperty("os.arch"));
        lines.add("日志框架  : " + BenchLog.describe());
        lines.add("控制台编码: " + System.out.charset().name());
        lines.addAll(banner);
        return lines;
    }

    private void writeHistoryHeaderIfNeeded() {
        if (historyHeaderWritten) {
            return;
        }
        Path history = directory.getParent().resolve("history.tsv");
        if (!Files.isRegularFile(history)) {
            appendLine(history, HISTORY_HEADER);
        }
        historyHeaderWritten = true;
    }

    private void appendLine(Path file, String line) {
        try {
            Files.writeString(file, line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            // 留底失败不该打断基准运行本身（结果仍在控制台上可见），但绝不能静默：
            // 否则用户看到"留底目录：…"就以为存下来了，事后翻目录才发现少行。
            // 写真正的 stderr（originalErr）：System.err 此刻已被 tee 到 report.txt，
            // 而 report.txt 正是可能写不进去的那个文件。
            originalErr.println("[recorder] 写留底文件失败，这一行没有落盘: " + file
                    + " —— " + e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    /**
     * 双写流：同时写到控制台与文件。
     * <p>
     * 这样"留底"不需要在每个输出点埋点 —— 包括子进程经由父进程 stdout 透传的输出，
     * 也会一起落进 report.txt。
     */
    private static final class TeeOutputStream extends OutputStream {
        private final OutputStream first;
        private final OutputStream second;

        private TeeOutputStream(OutputStream first, OutputStream second) {
            this.first = first;
            this.second = second;
        }

        @Override
        public void write(int b) throws IOException {
            first.write(b);
            second.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            first.write(b, off, len);
            second.write(b, off, len);
        }

        @Override
        public void flush() throws IOException {
            first.flush();
            second.flush();
        }

        @Override
        public void close() throws IOException {
            // 只关文件侧：控制台（System.out）必须保持可用。
            second.close();
        }
    }
}
