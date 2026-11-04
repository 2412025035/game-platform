package com.zyd.game.windowbench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * 生成一次运行的 {@code report.html}：自包含、可离线查看、每个指标都带注解。
 *
 * <h2>它解决什么问题</h2>
 * {@code report.txt} 适合回看与 diff，但不适合“给不熟悉这套指标的人看”：
 * 表格里只有列名与数字，而“这个数是干什么用的、怎么算是误读”过去只存在于口头说明里。
 * 于是最常见的误用不是算错，而是<b>读错</b>（把端到端延迟当服务时长去换算窗口、
 * 把“已提交未完成”当并发数、在没到平台期时给推荐值）。
 * 本类的目标就是让报告自己带上这层解释：<b>列注解 + 指标词典 + 适用前提</b>。
 *
 * <h2>约定</h2>
 * <ul>
 *   <li><b>自包含</b>：CSS 内联，无外部资源、无脚本。留底目录要能被拷走、被归档、
 *       在没有网络的环境里打开 —— 引用 CDN 的样式表会在这种场景下静默失效（变成无样式的纯文本，
 *       看起来像“文件坏了”）；</li>
 *   <li><b>不自动打开浏览器</b>：报告路径由 {@link RunRecorder} 打在报告末尾，由人决定要不要看。
 *       自动打开在 CI/无桌面环境里会变成“弹不出来还多一层报错”；</li>
 *   <li><b>注解的单一来源</b>是 {@link MetricGlossary}：列注解与词典章节都取自它，
 *       新增指标只改那一处，避免“表头改了、说明忘了”；</li>
 *   <li>本类<b>只读</b>输入、不打印任何东西：渲染结果返回给调用方落盘（便于单测直接断言字符串）。</li>
 * </ul>
 *
 * <h2>怎么读这份报告</h2>
 * 顶部卡片是“一眼结论”，中间是逐档位/逐列的数据表（列名可点，跳到文末词典），
 * 再往下是结论与适用前提，最后是词典与跨运行趋势。
 * <b>先看“是否到平台期”再看推荐窗口</b>：曲线还在上升时，“最大窗口的吞吐”不是能力上限，
 * 而是测试范围不够 —— 这一条是整份报告最容易误用的地方。
 */
public final class HtmlReport {

    private static final DateTimeFormatter GENERATED_AT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

    /** 趋势表最多回看多少个时间戳（多了没人看，还会把文件撑大）。 */
    private static final int TREND_LIMIT = 12;

    /** 通用表（舰队）趋势最多回看多少行。 */
    private static final int TABLE_TREND_LIMIT = 20;

    /**
     * 一次 Actor 测量（{@code results.tsv} 的一行 + 它的身份）。
     *
     * @param note    这一行来自哪个步骤（场景里用于对回步骤；单命令模式是命令名）
     * @param profile 被测档位名（GLOBAL / SWORN …）
     * @param adapter 负载来源（真实适配器类名或“内置模拟负载”）
     */
    public record Row(String note, String profile, String adapter, BenchResult result) {
    }

    /**
     * 一张通用表（舰队压测用）。
     * <p>
     * 表头与数据行都用制表符分隔的原始文本，与 {@link RunRecorder#recordRow} 的入参一致 ——
     * 不在这里解析成字段，是因为这些表的列集合由各自的 {@code historyHeader()} 决定，
     * 复制一份到这里等于多一处会漂移的定义。
     *
     * @param name   表名（{@code fleet} / {@code capacity}）
     * @param header 表头（制表符分隔）
     * @param rows   数据行（制表符分隔）
     */
    public record Table(String name, String header, List<String> rows) {
    }

    /**
     * 一段要原样保留的文本块（已经渲染好的报告正文）。
     * <p>
     * 为什么不一并结构化成表：这些块的排版本身就是信息（分节、对齐、括注）。
     * 强行解析成字段只会把“服务端自己算好的报告”变成“压测端猜出来的报告”。
     *
     * @param title 块标题
     * @param text  正文（保留换行）
     */
    public record Text(String title, String text) {
    }

    /**
     * 一条流程事件（{@code steps.tsv} 的一行）。
     */
    public record Step(String time, String kind, String label, String detail) {
    }

    /**
     * 渲染一次运行所需的全部输入。
     * <p>
     * 它是一次运行的“快照”而不是可变的运行状态：{@link RunRecorder} 在收尾时组装一次，
     * 之后只读。这样渲染逻辑是纯函数，可以拿构造出来的输入直接单测，不必真的跑一遍压测。
     *
     * @param command      子命令名（进目录名与标题）
     * @param startedAt    运行开始时间（人可读）
     * @param metaLines    运行元信息（与 {@code meta.txt} <b>同内容</b>，一行一条；
     *                     日志设施状态与控制台编码也在里面 —— 它们是"日志是否会丢行"的线索）
     * @param rows         Actor 测量行
     * @param tables       通用表（舰队压测）
     * @param texts        已渲染的文本块（舰队/场景的详细结果）
     * @param steps        流程事件
     * @param conclusion   结论正文（{@code conclusion.txt} 的那一段），可为空
     * @param preconditions 适用前提与已知局限
     * @param historyHeader Actor 跨运行汇总表的表头（可为空列表）
     * @param historyRows   Actor 跨运行汇总表的数据行（原始 TSV 行）
     * @param tableHistory  各通用表的跨运行历史行（表名 → 原始 TSV 行）
     */
    public record Run(String command, String startedAt, List<String> metaLines,
                      List<Row> rows, List<Table> tables, List<Text> texts, List<Step> steps,
                      String conclusion, List<String> preconditions,
                      List<String> historyHeader, List<String> historyRows,
                      Map<String, List<String>> tableHistory) {

        /** 取一张通用表（按表名找，找不到返回空）。 */
        public Optional<Table> table(String name) {
            return tables.stream().filter(t -> t.name().equals(name)).findFirst();
        }

        /** 取某张通用表的跨运行历史行（没有就是空列表）。 */
        public List<String> historyOf(String table) {
            return tableHistory.getOrDefault(table, List.of());
        }
    }

    private HtmlReport() {
    }

    /**
     * 渲染并写入 {@code <runDir>/report.html}（UTF-8，覆盖写）。
     *
     * @return 写出的文件路径
     */
    public static Path write(Path directory, Run run) throws IOException {
        Path target = directory.resolve("report.html");
        Files.writeString(target, render(run), StandardCharsets.UTF_8);
        return target;
    }

    /**
     * 渲染完整 HTML 文本（纯函数，无 I/O）。
     */
    public static String render(Run run) {
        StringBuilder out = new StringBuilder(16384);
        out.append("<!DOCTYPE html>\n<html lang=\"zh-CN\">\n<head>\n")
                .append("<meta charset=\"utf-8\">\n")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
                .append("<title>").append(escape(run.command())).append(" — windowbench 报告</title>\n")
                .append("<style>\n").append(CSS).append("</style>\n</head>\n<body>\n");

        appendHeader(out, run);
        appendCards(out, run);
        appendMeta(out, run);
        appendActorTable(out, run);
        appendGenericTables(out, run);
        appendTexts(out, run);
        appendConclusion(out, run);
        appendSteps(out, run);
        appendGlossary(out);
        appendTrend(out, run);
        appendFooter(out, run);

        out.append("</body>\n</html>\n");
        return out.toString();
    }

    // ======================================================================
    // 各章节
    // ======================================================================

    private static void appendHeader(StringBuilder out, Run run) {
        out.append("<header>\n")
                .append("<h1>windowbench 压测报告</h1>\n")
                .append("<p class=\"sub\">命令 <code>").append(escape(run.command()))
                .append("</code> · 开始于 ").append(escape(run.startedAt()))
                .append(" · 生成于 ").append(escape(LocalDateTime.now().format(GENERATED_AT)))
                .append("</p>\n</header>\n");
    }

    /**
     * 概览卡片：把“一眼就该看到的东西”从表里提出来。
     * <p>
     * 刻意把“是否到平台期”放在推荐窗口<b>之前</b>：曲线还在上升时推荐值没有意义，
     * 而卡片顺序会影响阅读顺序。
     */
    private static void appendCards(StringBuilder out, Run run) {
        out.append("<section>\n<h2>概览</h2>\n<div class=\"cards\">\n");
        if (!run.rows().isEmpty()) {
            List<BenchResult> results = run.rows().stream().map(Row::result).toList();
            BenchResult peak = results.get(0);
            for (BenchResult result : results) {
                if (result.throughputPerSec() > peak.throughputPerSec()) {
                    peak = result;
                }
            }
            // 窗口相关卡片只在"真的扫了多个窗口"时出现：advise/moduleGate 这类命令是固定窗口、
            // 只改额度，此时按窗口求"推荐窗口/是否到平台期"会得出毫无意义的结论
            // （实测踩过：5 个额度档位的窗口都是 512，卡片却写着"已测范围内最小可接受窗口 512"）。
            long distinctWindows = results.stream().map(BenchResult::window).distinct().count();
            if (distinctWindows > 1) {
                BenchResult.SweepConclusion conclusion = BenchResult.conclude(results, 95);
                peak = conclusion.peak();
                boolean plateau = conclusion.plateauReached();
                card(out, "档位数", String.valueOf(results.size()), "本次跑了几档（每档一个独立 JVM）", null);
                card(out, "峰值吞吐", fmt(peak.throughputPerSec()) + " msg/s", "窗口 " + peak.window(), null);
                card(out, "是否到平台期", plateau ? "是" : "否",
                        plateau ? "再加窗口吞吐也不再涨" : "曲线仍在上升：最大窗口仍不够，别把峰值当上限",
                        plateau ? "ok" : "warn");
                if (conclusion.recommended() != null) {
                    BenchResult recommended = conclusion.recommended();
                    card(out, plateau ? "推荐窗口" : "已测范围内最小可接受窗口",
                            String.valueOf(recommended.window()),
                            "吞吐 " + fmt(recommended.throughputPerSec()) + " msg/s = 峰值的 "
                                    + fmt(recommended.throughputPerSec() * 100.0d / peak.throughputPerSec()) + "%",
                            null);
                }
            } else {
                card(out, "测量档位数", String.valueOf(results.size()),
                        "同一个窗口下的 " + results.size() + " 次测量（窗口 " + peak.window() + "）", null);
                card(out, "峰值吞吐", fmt(peak.throughputPerSec()) + " msg/s",
                        "测量中的最好一次（同一窗口，差异来自额度/负载）", null);
            }
            double cpu = results.stream().mapToDouble(BenchResult::processCpuMaxPercent).max().orElse(-1.0d);
            card(out, "进程 CPU 峰值", cpu < 0 ? "n/a" : fmt(cpu) + " %",
                    cpu >= 90.0d ? "已接近打满：加窗口不会涨吞吐、只会抬高 P99"
                            : (cpu < 60.0d ? "远未打满：瓶颈大概率不在 CPU" : "尚未打满"),
                    cpu >= 90.0d ? "bad" : null);
            long rejected = results.stream().mapToLong(BenchResult::rejected).sum();
            card(out, "背压拒绝合计", String.valueOf(rejected),
                    rejected > 0 ? "提交速率超过消费能力：这些档位的吞吐不是“能力”，是“被拒的量”"
                            : "正常水位（没有触发背压）",
                    rejected > 0 ? "bad" : "ok");
            long incomplete = results.stream().filter(BenchResult::incomplete).count();
            if (incomplete > 0) {
                card(out, "超时未跑完", incomplete + " 档",
                        "这些档位的数字只是“跑了多久算多久”，不能当稳定值", "bad");
            }
        }
        appendAdviceCards(out, run);
        if (run.table("capacity").isPresent()) {
            Table capacity = run.table("capacity").get();
            if (!capacity.rows().isEmpty()) {
                List<String> last = split(capacity.rows().get(capacity.rows().size() - 1));
                if (last.size() >= 7) {
                    card(out, "实测边界", last.get(1) + " 个玩家", "最大的“干净”档位", "ok");
                    card(out, "退化起点", last.get(2) + " 个玩家", "最小的“不干净”档位", "bad");
                    card(out, "建议承载量", last.get(3) + " 个玩家", "实测边界 × 安全系数（默认 0.7）", null);
                    card(out, "档位数", last.get(4), "本次扫描的玩家数档位个数", null);
                }
            }
        }
        if (run.table("fleet").isPresent() && !run.table("fleet").get().rows().isEmpty()) {
            Table fleet = run.table("fleet").get();
            String newest = fleet.rows().get(fleet.rows().size() - 1);
            List<String> cells = split(newest);
            if (cells.size() >= 16) {
                card(out, "本轮判定", cells.get(15), "clean / DEGRADED / DEGRADED(前提)", verdictClass(cells.get(15)));
                card(out, "峰值在线", cells.get(3) + " 个玩家", "承载量按峰值算，不是按配置的玩家数", null);
                card(out, "吞吐", cells.get(5) + " 请求/秒", "脚本 " + cells.get(2), null);
                card(out, "业务延迟 P99", cells.get(8) + " ms", "p95 = " + cells.get(7) + " ms", null);
            }
        }
        out.append("</div>\n</section>\n");
    }

    /**
     * 模块额度建议的概览卡片：把"总额度需求 vs 窗口"一眼摆出来。
     * <p>
     * 这是 advise 模式最该先看到的两个数：<b>建议额度之和</b>与<b>单模块上限</b>。
     * 前者超过窗口就说明这些模块在忙时只能互相等（读法见报告里的全局检查）。
     */
    private static void appendAdviceCards(StringBuilder out, Run run) {
        Table advice = run.table("moduleAdvice").orElse(null);
        if (advice == null || advice.rows().isEmpty()) {
            return;
        }
        List<String> header = split(advice.header());
        int needAt = header.indexOf("需求额度");
        int grantedAt = header.indexOf("分配额度");
        int demandAt = header.indexOf("并发需求");
        int natureAt = header.indexOf("负载性质");
        int cutAt = header.indexOf("削减");
        if (grantedAt < 0) {
            return;
        }
        int grantedSum = 0;
        int needSum = 0;
        int demandSum = 0;
        int queuing = 0;
        int cpuSaturated = 0;
        for (String row : advice.rows()) {
            List<String> cells = split(row);
            grantedSum += (int) parseDouble(cell(cells, grantedAt));
            if (needAt >= 0) {
                needSum += (int) parseDouble(cell(cells, needAt));
            }
            if (demandAt >= 0) {
                demandSum += (int) parseDouble(cell(cells, demandAt));
            }
            if (cutAt >= 0 && cell(cells, cutAt).contains("会排队")) {
                queuing++;
            }
            if (natureAt >= 0 && cell(cells, natureAt).contains("CPU 饱和")) {
                cpuSaturated++;
            }
        }
        card(out, "建议模块数", String.valueOf(advice.rows().size()),
                "本次给建议的模块", null);
        card(out, "平均并发需求", String.valueOf(demandSum),
                "Σ λᵢ × Sᵢ —— 这才是“窗口够不够”的判据（超过窗口就一定互相挤占）", null);
        card(out, "分配额度合计", String.valueOf(grantedSum),
                "需求合计 " + needSum + "；额度之和大于窗口只说明它们不能同时到上限", null);
        if (queuing > 0) {
            card(out, "会被削到排队", queuing + " 个",
                    "窗口连最低可用额度都装不下：必须提高窗口，削额度解决不了", "bad");
        } else if (needSum > grantedSum) {
            card(out, "削减了余量", (needSum - grantedSum) + " 额度",
                    "仍在最低可用额度之上（不会排队）；流量涨过余量时需提高窗口", "warn");
        }
        if (cpuSaturated > 0) {
            card(out, "CPU 饱和模块", cpuSaturated + " 个",
                    "这些模块加额度没用：要先降 CPU 或把它拆出去", "warn");
        }
    }

    private static void appendMeta(StringBuilder out, Run run) {
        out.append("<section>\n<h2>运行元信息</h2>\n<pre class=\"meta\">");
        for (String line : run.metaLines()) {
            out.append(escape(line)).append('\n');
        }
        out.append("</pre>\n<p class=\"hint\">元信息回答了“这份数字是在哪台机器、什么参数、什么版本、"
                + "什么日志设施下拿到的” —— 脱离它，跨运行对比没有意义。</p>\n</section>\n");
    }

    /**
     * Actor 逐档位结果表：列名可点（跳到文末词典），悬停也能看到一行摘要。
     */
    private static void appendActorTable(StringBuilder out, Run run) {
        if (run.rows().isEmpty()) {
            return;
        }
        out.append("<section>\n<h2>逐档位结果</h2>\n")
                .append("<table>\n<thead><tr>");
        for (Col col : ACTOR_COLUMNS) {
            String label = col.label();
            Optional<MetricGlossary.Entry> entry = MetricGlossary.find(col.glossaryKey());
            if (entry.isPresent()) {
                out.append("<th title=\"").append(attr(entry.get().meaning() + " 怎么读："
                                + entry.get().howToRead()))
                        .append("\"><a href=\"#").append(anchor(entry.get().name())).append("\">")
                        .append(escape(label)).append("</a></th>");
            } else {
                out.append("<th>").append(escape(label)).append("</th>");
            }
        }
        out.append("</tr></thead>\n<tbody>\n");
        for (Row row : run.rows()) {
            out.append("<tr>");
            for (Col col : ACTOR_COLUMNS) {
                out.append("<td").append(col.numeric() ? " class=\"num\"" : "").append('>')
                        .append(escape(col.value().apply(row)))
                        .append("</td>");
            }
            out.append("</tr>\n");
        }
        out.append("</tbody>\n</table>\n");
        out.append("<p class=\"hint\">列名可点，跳到文末<a href=\"#glossary\">指标词典</a>。"
                + "表格按“提交顺序”排列；同一档位在 results.tsv 里各占一行，便于排序与画曲线。</p>\n");
        out.append("</section>\n");
    }

    /**
     * 通用表（舰队：逐档位结果 + 承载量扫描结论）。
     */
    private static void appendGenericTables(StringBuilder out, Run run) {
        for (Table table : run.tables()) {
            out.append("<section>\n<h2>").append(escape(tableTitle(table.name())))
                    .append(" <span class=\"tag\">").append(escape(table.name())).append("</span></h2>\n");
            appendTsvTable(out, split(table.header()), table.rows());
            out.append("</section>\n");
        }
    }

    private static void appendTsvTable(StringBuilder out, List<String> header, List<String> rows) {
        out.append("<table>\n<thead><tr>");
        for (String column : header) {
            Optional<MetricGlossary.Entry> entry = MetricGlossary.find(column);
            if (entry.isPresent()) {
                out.append("<th title=\"").append(attr(entry.get().meaning() + " 怎么读："
                                + entry.get().howToRead()))
                        .append("\"><a href=\"#").append(anchor(entry.get().name())).append("\">")
                        .append(escape(column)).append("</a></th>");
            } else {
                out.append("<th>").append(escape(column)).append("</th>");
            }
        }
        out.append("</tr></thead>\n<tbody>\n");
        for (String row : rows) {
            List<String> cells = split(row);
            out.append("<tr>");
            for (int i = 0; i < header.size(); i++) {
                String value = i < cells.size() ? cells.get(i) : "";
                String cls = value.matches("-?\\d+(\\.\\d+)?") ? " class=\"num\"" : "";
                out.append("<td").append(cls).append('>').append(escape(value)).append("</td>");
            }
            out.append("</tr>\n");
        }
        out.append("</tbody>\n</table>\n");
    }

    private static void appendTexts(StringBuilder out, Run run) {
        if (run.texts().isEmpty()) {
            return;
        }
        out.append("<section>\n<h2>详细结果</h2>\n")
                .append("<p class=\"hint\">下面几段是压测端与服务端给出的原始排版结果（保留原样），"
                        + "字段含义见文末词典。</p>\n");
        for (Text text : run.texts()) {
            out.append("<details open>\n<summary>").append(escape(text.title())).append("</summary>\n")
                    .append("<pre>").append(escape(text.text())).append("</pre>\n</details>\n");
        }
        out.append("</section>\n");
    }

    private static void appendConclusion(StringBuilder out, Run run) {
        boolean hasConclusion = run.conclusion() != null && !run.conclusion().isBlank();
        boolean hasPreconditions = !run.preconditions().isEmpty();
        if (!hasConclusion && !hasPreconditions) {
            return;
        }
        out.append("<section>\n<h2>结论</h2>\n");
        if (hasConclusion) {
            out.append("<pre class=\"conclusion\">").append(escape(run.conclusion())).append("</pre>\n");
        }
        if (hasPreconditions) {
            out.append("<h3>适用前提与已知局限</h3>\n<ul class=\"preconditions\">\n");
            for (String line : run.preconditions()) {
                out.append("<li>").append(escape(line)).append("</li>\n");
            }
            out.append("</ul>\n<p class=\"hint\">这一节与结论同等重要：数字脱离前提就会被误用"
                    + "（例如“推荐窗口 N”只在“下游能承接同等在途请求”时才成立）。</p>\n");
        }
        out.append("</section>\n");
    }

    private static void appendSteps(StringBuilder out, Run run) {
        if (run.steps().isEmpty()) {
            return;
        }
        out.append("<section>\n<h2>流程事件</h2>\n")
                .append("<p class=\"hint\">来自 steps.tsv：阶段、停顿、每次 run 的开始与断言结果。"
                        + "它的用途是复盘“第 3 步停顿了 10 秒之后数字才好”这类因果关系。</p>\n")
                .append("<table class=\"steps\">\n<thead><tr><th>时间</th><th>类型</th><th>标签</th><th>详情</th></tr></thead>\n<tbody>\n");
        for (Step step : run.steps()) {
            out.append("<tr><td class=\"nowrap\">").append(escape(step.time())).append("</td><td>")
                    .append(escape(step.kind())).append("</td><td>").append(escape(step.label()))
                    .append("</td><td>").append(escape(step.detail())).append("</td></tr>\n");
        }
        out.append("</tbody>\n</table>\n</section>\n");
    }

    private static void appendGlossary(StringBuilder out) {
        out.append("<section id=\"glossary\">\n<h2>指标词典</h2>\n")
                .append("<p class=\"hint\">每个指标三件事：<b>是什么</b>（怎么测出来的）、"
                        + "<b>怎么读</b>、以及<b>最容易误读的地方</b>。"
                        + "表头的列名链接都指到这里。</p>\n")
                .append("<table class=\"glossary\">\n<thead><tr><th>指标</th><th>中文名</th>"
                        + "<th>是什么</th><th>怎么读 / 易误读</th></tr></thead>\n<tbody>\n");
        for (MetricGlossary.Entry entry : MetricGlossary.all()) {
            out.append("<tr id=\"").append(anchor(entry.name())).append("\">")
                    .append("<td class=\"nowrap\"><code>").append(escape(entry.name())).append("</code></td>")
                    .append("<td class=\"nowrap\">").append(escape(entry.title())).append("</td>")
                    .append("<td>").append(escape(entry.meaning())).append("</td>")
                    .append("<td>").append(escape(entry.howToRead())).append("</td></tr>\n");
        }
        out.append("</tbody>\n</table>\n</section>\n");
    }

    /**
     * 跨运行趋势。
     * <p>
     * Actor 侧刻意<b>按“档位 + 负载”过滤</b>再聚合到“每个时间戳一行”：不同档位/不同负载的
     * 吞吐没有可比性，混在一张表里会得出“昨天更快”这种无法解释的结论。
     */
    private static void appendTrend(StringBuilder out, Run run) {
        List<String> actorHistory = actorTrend(run);
        Map<String, List<String>> tableTrends = tableTrends(run);
        if (actorHistory.isEmpty() && tableTrends.isEmpty()) {
            return;
        }
        out.append("<section>\n<h2>跨运行趋势</h2>\n");
        if (!actorHistory.isEmpty()) {
            out.append("<h3>同档位 + 同负载：每次运行的峰值</h3>\n")
                    .append("<p class=\"hint\">只统计与本次运行<b>同档位、同负载</b>的行 —— "
                            + "换负载（模拟↔真实业务）或换档位之后的数字不可与本次直接比较。"
                            + "峰值直接取自 history.tsv 的原值（两位小数），不做二次四舍五入。</p>\n")
                    .append("<table>\n<thead><tr><th>时间</th><th>档位数</th><th>峰值吞吐</th>"
                            + "<th>峰值窗口</th><th>备注</th></tr></thead>\n<tbody>\n");
            for (String row : actorHistory) {
                List<String> cells = split(row);
                out.append("<tr>");
                for (int i = 0; i < 4; i++) {
                    out.append("<td").append(i == 1 || i == 2 || i == 3 ? " class=\"num\"" : "").append('>')
                            .append(escape(i < cells.size() ? cells.get(i) : "")).append("</td>");
                }
                out.append("<td>").append(escape(cells.size() > 4 ? cells.get(4) : "")).append("</td>");
                out.append("</tr>\n");
            }
            out.append("</tbody>\n</table>\n");
        }
        for (Map.Entry<String, List<String>> entry : tableTrends.entrySet()) {
            Table table = run.table(entry.getKey()).orElse(null);
            List<String> rows = entry.getValue();
            out.append("<h3>").append(escape(tableTitle(entry.getKey())))
                    .append("：最近 ").append(rows.size()).append(" 行</h3>\n");
            if (table != null) {
                appendTsvTable(out, split(table.header()), rows);
            }
        }
        out.append("</section>\n");
    }

    private static List<String> actorTrend(Run run) {
        if (run.rows().isEmpty() || run.historyHeader().isEmpty()) {
            return List.of();
        }
        Row first = run.rows().get(0);
        List<String> header = run.historyHeader();
        int profileAt = header.indexOf("profile");
        int adapterAt = header.indexOf("adapter");
        int windowAt = header.indexOf("window");
        int throughputAt = header.indexOf("throughput");
        int rejectedAt = header.indexOf("rejected");
        if (windowAt < 0 || throughputAt < 0 || profileAt < 0 || adapterAt < 0) {
            return List.of();
        }
        Map<String, String[]> perRun = new LinkedHashMap<>();
        for (String line : run.historyRows()) {
            List<String> cells = split(line);
            if (cells.size() <= throughputAt) {
                continue;
            }
            if (!blankIfNull(first.profile()).equals(cell(cells, profileAt))
                    || !blankIfNull(first.adapter()).equals(cell(cells, adapterAt))) {
                continue;
            }
            String timestamp = cell(cells, 0);
            String[] aggregate = perRun.get(timestamp);
            double throughput = parseDouble(cell(cells, throughputAt));
            if (aggregate == null) {
                perRun.put(timestamp, new String[]{"1", cell(cells, throughputAt), cell(cells, windowAt),
                        parseDouble(cell(cells, rejectedAt)) > 0 ? "含背压拒绝" : ""});
            } else {
                int count = Integer.parseInt(aggregate[0]) + 1;
                aggregate[0] = String.valueOf(count);
                if (throughput > parseDouble(aggregate[1])) {
                    // 直接用 history.tsv 里的原值，不再二次格式化：两次四舍五入会让趋势里的峰值
                    // 与上方卡片差最后一位（实测 7207.8 vs 7207.9），看起来像两个数字。
                    aggregate[1] = cell(cells, throughputAt);
                    aggregate[2] = cell(cells, windowAt);
                }
                if (parseDouble(cell(cells, rejectedAt)) > 0) {
                    aggregate[3] = "含背压拒绝";
                }
            }
        }
        List<Map.Entry<String, String[]>> entries = new ArrayList<>(perRun.entrySet());
        List<String> rows = new ArrayList<>();
        int from = Math.max(0, entries.size() - TREND_LIMIT);
        for (int i = entries.size() - 1; i >= from; i--) {
            Map.Entry<String, String[]> entry = entries.get(i);
            rows.add(String.join("\t", entry.getKey(), entry.getValue()[0], entry.getValue()[1],
                    entry.getValue()[2], entry.getValue()[3]));
        }
        return rows;
    }

    /**
     * 通用表的跨运行历史：同一个表名的 history 文件（{@code <table>-history.tsv}）。
     */
    private static Map<String, List<String>> tableTrends(Run run) {
        Map<String, List<String>> trends = new LinkedHashMap<>();
        for (Table table : run.tables()) {
            List<String> history = run.historyOf(table.name());
            if (history.isEmpty()) {
                continue;
            }
            trends.put(table.name(), history.subList(Math.max(0, history.size() - TABLE_TREND_LIMIT), history.size()));
        }
        return trends;
    }

    private static void appendFooter(StringBuilder out, Run run) {
        out.append("<footer>\n<p>由 windowbench 生成 · 命令 <code>")
                .append(escape(run.command()))
                .append("</code> · 同目录还有 meta.txt（运行元信息）、report.txt（完整控制台输出）、"
                        + "results.tsv / steps.tsv（机器可读留底）、conclusion.txt（结论）。</p>\n")
                .append("<p>本文件自包含（内联样式、无脚本、无外部资源），可直接归档或拷给别人查看。</p>\n")
                .append("</footer>\n");
    }

    // ======================================================================
    // 辅助
    // ======================================================================

    /**
     * Actor 结果表的列定义。
     * <p>
     * 不直接复用 {@link BenchResult#header()}：控制台表头为对齐用了缩写（{@code peakRun}），
     * 而 HTML 更在意“与词典的名字一致、可点击”，所以这里显式列一遍，
     * 并通过 {@code glossaryKey} 指回词典里的规范名（对不上就是报告有缺口，见下测）。
     */
    private record Col(String label, String glossaryKey, Function<Row, String> value, boolean numeric) {
    }

    private static final List<Col> ACTOR_COLUMNS = List.of(
            new Col("窗口", "window", r -> String.valueOf(r.result().window()), true),
            new Col("档位", "profile", r -> blankIfNull(r.profile()), false),
            new Col("负载", "adapter", r -> blankIfNull(r.adapter()), false),
            new Col("提交", "messages", r -> String.valueOf(r.result().messages()), true),
            new Col("完成", "completed", r -> String.valueOf(r.result().completed()), true),
            new Col("拒绝", "rejected", r -> String.valueOf(r.result().rejected()), true),
            new Col("吞吐 msg/s", "throughput", r -> fmt(r.result().throughputPerSec()), true),
            new Col("CPU %", "cpu%", r -> r.result().processCpuMaxPercent() < 0.0d
                    ? "n/a" : fmt(r.result().processCpuMaxPercent()), true),
            new Col("服务P50 us", "svcP50us", r -> r.result().serviceTimingAvailable()
                    ? String.valueOf(r.result().serviceP50Us()) : "n/a", true),
            new Col("服务P99 us", "svcP99us", r -> r.result().serviceTimingAvailable()
                    ? String.valueOf(r.result().serviceP99Us()) : "n/a", true),
            new Col("排队P99 ms", "queueP99ms", r -> String.valueOf(r.result().queueP99Ms()), true),
            new Col("端到端P50 ms", "e2eP50ms", r -> String.valueOf(r.result().e2eP50Ms()), true),
            new Col("端到端P99 ms", "e2eP99ms", r -> String.valueOf(r.result().e2eP99Ms()), true),
            new Col("在途峰值", "peakRunning", r -> String.valueOf(r.result().peakRunning()), true),
            new Col("备注", "note", r -> rowNote(r), false));

    /**
     * 备注列：把“这一行有没有问题”直接写在行里，而不是让人回头翻 notes。
     */
    private static String rowNote(Row row) {
        StringBuilder sb = new StringBuilder(blankIfNull(row.note()));
        if (row.result().incomplete()) {
            sb.append(sb.length() > 0 ? "；" : "").append("超时未跑完（数字不完整）");
        }
        if (row.result().profileMismatchSuspected()) {
            sb.append(sb.length() > 0 ? "；" : "").append("疑似档位不符（邮箱数为 0 但已完成消息）");
        }
        if (row.result().peakSampleTooCoarse()) {
            sb.append(sb.length() > 0 ? "；" : "").append("在途峰值采样不到（负载并发深度不足）");
        }
        return sb.toString();
    }

    private static void card(StringBuilder out, String title, String value, String note, String cssClass) {
        out.append("<div class=\"card").append(cssClass == null ? "" : " " + cssClass).append("\">\n")
                .append("<div class=\"k\">").append(escape(title)).append("</div>\n")
                .append("<div class=\"v\">").append(escape(value)).append("</div>\n")
                .append("<div class=\"n\">").append(escape(note)).append("</div>\n</div>\n");
    }

    private static String tableTitle(String name) {
        return switch (name) {
            case "fleet" -> "逐档位舰队结果";
            case "capacity" -> "承载量扫描结论";
            case "moduleAdvice" -> "模块额度建议";
            default -> name;
        };
    }

    /** 判定串 → 卡片配色（clean=绿 / 容量退化=红 / 前提退化=琥珀）。 */
    private static String verdictClass(String verdict) {
        if (verdict == null) {
            return null;
        }
        if (verdict.startsWith("clean")) {
            return "ok";
        }
        return verdict.contains("前提") ? "warn" : "bad";
    }

    private static String anchor(String name) {
        return "m-" + name.replaceAll("[^0-9A-Za-z\\u4e00-\\u9fa5]", "-");
    }

    private static List<String> split(String tsv) {
        return tsv == null || tsv.isEmpty() ? List.of() : List.of(tsv.split("\t", -1));
    }

    private static String cell(List<String> cells, int index) {
        return index >= 0 && index < cells.size() ? cells.get(index) : "";
    }

    private static double parseDouble(String value) {
        try {
            return Double.parseDouble(value.trim());
        } catch (NumberFormatException e) {
            return 0.0d;
        }
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    private static String blankIfNull(String value) {
        return value == null ? "" : value;
    }

    /** HTML 正文转义：数据来自配置文件、业务返回值与异常消息，不转义就会把报告写成半张 DOM。 */
    static String escape(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(text.length() + 16);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&#39;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 属性值转义：换行会截断 title 属性，所以换成空格。 */
    private static String attr(String text) {
        return escape(text == null ? "" : text.replace('\n', ' ').replace('\r', ' '));
    }

    private static final String CSS = """
            :root { color-scheme: light dark; }
            * { box-sizing: border-box; }
            body { margin: 0 auto; padding: 32px 20px 64px; max-width: 1180px;
                   font: 15px/1.6 "Segoe UI", "Microsoft YaHei", system-ui, sans-serif; color: #1f2328; background: #f6f7f9; }
            h1 { font-size: 26px; margin: 0 0 4px; }
            h2 { font-size: 19px; margin: 0 0 12px; padding-bottom: 6px; border-bottom: 2px solid #d8dee4; }
            h3 { font-size: 16px; margin: 20px 0 8px; }
            header { margin-bottom: 24px; }
            .sub { color: #57606a; margin: 0; }
            section { background: #fff; border: 1px solid #d8dee4; border-radius: 10px;
                      padding: 20px; margin: 0 0 20px; }
            code { background: #eff1f3; padding: 1px 5px; border-radius: 4px; font-size: 13px; }
            .cards { display: grid; gap: 12px; grid-template-columns: repeat(auto-fill, minmax(190px, 1fr)); }
            .card { border: 1px solid #d8dee4; border-left: 4px solid #8c959f; border-radius: 8px; padding: 12px 14px; background: #fbfcfd; }
            .card .k { font-size: 12px; color: #57606a; letter-spacing: .04em; }
            .card .v { font-size: 22px; font-weight: 600; margin: 4px 0; }
            .card .n { font-size: 12px; color: #57606a; }
            .card.ok { border-left-color: #1a7f37; }
            .card.warn { border-left-color: #bf8700; }
            .card.bad { border-left-color: #cf222e; }
            table { width: 100%; border-collapse: collapse; font-size: 13px; margin-top: 8px; }
            th, td { border: 1px solid #d8dee4; padding: 6px 9px; text-align: left; vertical-align: top; }
            th { background: #eff2f5; position: sticky; top: 0; z-index: 1; }
            th a { color: #1f2328; text-decoration: none; border-bottom: 1px dotted #8c959f; }
            th a:hover { color: #0969da; }
            tbody tr:nth-child(even) { background: #fafbfc; }
            td.num { text-align: right; font-variant-numeric: tabular-nums; }
            td.nowrap, th.nowrap { white-space: nowrap; }
            pre { background: #f6f8fa; border: 1px solid #d8dee4; border-radius: 8px;
                  padding: 12px; overflow: auto; font-size: 12.5px; line-height: 1.5;
                  font-family: Consolas, "Cascadia Mono", monospace; }
            pre.conclusion { background: #f0f7f2; border-color: #b7dfc2; }
            pre.meta { background: #f6f8fa; }
            details { margin: 10px 0; }
            summary { cursor: pointer; font-weight: 600; }
            ul.preconditions { margin: 8px 0 0; padding-left: 22px; }
            ul.preconditions li { margin: 4px 0; }
            .hint { color: #57606a; font-size: 12.5px; margin: 8px 0 0; }
            .tag { font-size: 11px; font-weight: 400; color: #57606a; border: 1px solid #d8dee4;
                   border-radius: 999px; padding: 1px 8px; vertical-align: middle; }
            table.glossary td, table.glossary th { font-size: 12.5px; }
            table.glossary code { background: transparent; padding: 0; }
            footer { color: #57606a; font-size: 12.5px; }
            @media print { body { background: #fff; } section { break-inside: avoid; border: none; padding: 0 0 12px; } }
            """;
}
