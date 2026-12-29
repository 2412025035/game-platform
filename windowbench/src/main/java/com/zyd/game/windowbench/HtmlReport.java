package com.zyd.game.windowbench;

import java.io.IOException;
import java.io.InputStream;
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
 * {@code report.txt} 适合回看与 diff，但不适合给不熟悉这套指标的人看：
 * 表格里只有列名与数字，而“这个数是干什么用的、怎么算是误读”过去只存在于口头说明里。
 * 于是最常见的误用不是算错，而是读错（把端到端延迟当服务时长去换算窗口、
 * 把“已提交未完成”当并发数、在没到平台期时给推荐值）。
 *
 * <h2>约定</h2>
 * <ul>
 *   <li><b>自包含</b>：样式、Vue 运行时与报告应用全部内联，无外部资源（无 CDN、无 src 引用）。
 *       留底目录要能被拷走、被归档、在没有网络的环境里打开；引用外部资源会在这种场景下静默失效；</li>
 *   <li><b>脚本内联、需要 JavaScript</b>：报告由 Vue 在浏览器里渲染。中英文与主题切换都是纯前端状态，
 *       数据以 JSON 内联在 HTML 里，不重新计算；脚本失效时页面只剩 {@code <noscript>} 提示；</li>
 *   <li><b>注解的单一来源</b>是 {@link MetricGlossary}：列注解与词典章节都取自它，
 *       英文版本也在同一处登记（由 {@code MetricGlossaryTest} 守卫完整性）；</li>
 *   <li>本类只读输入、不打印任何东西：渲染结果返回给调用方落盘（便于单测直接断言字符串）。</li>
 * </ul>
 */
public final class HtmlReport {

    private static final DateTimeFormatter GENERATED_AT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.ROOT);

    /** 趋势表最多回看多少个时间戳（多了没人看，还会把文件撑大）。 */
    private static final int TREND_LIMIT = 12;

    /** 通用表（舰队）趋势最多回看多少行。 */
    private static final int TABLE_TREND_LIMIT = 20;

    private static final String CSS = resource("/windowbench/report/report.css");
    private static final String VUE_JS = resource("/windowbench/report/vue.global.prod.js");
    private static final String APP_JS = resource("/windowbench/report/report-app.js");

    /** 在样式生效前先把语言 / 主题定下来，避免英文用户看到一闪而过的中文。 */
    private static final String EARLY_SCRIPT =
            "(function(){try{var q=(location.search.match(/[?&]lang=(zh|en)/)||[])[1];"
                    + "var l=q||localStorage.getItem('windowbench.report.lang');"
                    + "var m=localStorage.getItem('windowbench.report.theme');var r=document.documentElement;"
                    + "r.setAttribute('data-lang',l==='en'?'en':'zh');r.setAttribute('lang',l==='en'?'en':'zh-CN');"
                    + "var d=(m==='light'||m==='dark')?m:((window.matchMedia&&window.matchMedia('(prefers-color-scheme: dark)').matches)?'dark':'light');"
                    + "r.setAttribute('data-theme',d);}catch(e){}})();";

    private static final String NOSCRIPT =
            "本报告由 Vue 在浏览器里渲染，需要启用 JavaScript。"
                    + " / This report is rendered by Vue and requires JavaScript.";

    /**
     * 一次 Actor 测量（{@code results.tsv} 的一行 + 它的身份）。
     *
     * @param note    这一行来自哪个步骤（场景里用于对回步骤；单命令模式是命令名）
     * @param profile 被测档位名（NORMAL / CRITICAL / BEST_EFFORT）
     * @param adapter 负载来源（真实适配器类名或“内置模拟负载”）
     */
    public record Row(String note, String profile, String adapter, BenchResult result) {
    }

    /**
     * 一张通用表（舰队压测用）。
     *
     * @param name   表名（{@code fleet} / {@code capacity}）
     * @param header 表头（制表符分隔）
     * @param rows   数据行（制表符分隔）
     */
    public record Table(String name, String header, List<String> rows) {
    }

    /**
     * 一段要原样保留的文本块（已经渲染好的报告正文）。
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
        String json = json(model(run));
        StringBuilder out = new StringBuilder(json.length() + CSS.length() + VUE_JS.length() + APP_JS.length() + 2048);
        out.append("<!DOCTYPE html>\n<html lang=\"zh-CN\" data-lang=\"zh\">\n<head>\n")
                .append("<meta charset=\"utf-8\">\n")
                .append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
                .append("<title>").append(htmlEscape(run.command())).append(" - windowbench</title>\n")
                .append("<script>").append(EARLY_SCRIPT).append("</script>\n")
                .append("<style>\n").append(CSS).append("</style>\n")
                .append("</head>\n<body>\n")
                .append("<div id=\"wb-app\" v-cloak></div>\n")
                .append("<noscript><div class=\"wb-noscript\">").append(NOSCRIPT).append("</div></noscript>\n")
                .append("<script type=\"application/json\" id=\"wb-data\">").append(json).append("</script>\n")
                .append("<script>").append(VUE_JS).append("</script>\n")
                .append("<script>").append(APP_JS).append("</script>\n")
                .append("</body>\n</html>\n");
        return out.toString();
    }

    // ======================================================================
    // 模型
    // ======================================================================

    private static Map<String, Object> model(Run run) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("command", run.command());
        model.put("startedAt", run.startedAt());
        model.put("generatedAt", LocalDateTime.now().format(GENERATED_AT));
        model.put("meta", run.metaLines());
        model.put("cards", cards(run));
        model.put("actor", actor(run));
        model.put("tables", tables(run));
        model.put("texts", texts(run));
        model.put("conclusion", run.conclusion() == null ? "" : run.conclusion());
        model.put("preconditions", run.preconditions());
        model.put("steps", steps(run));
        model.put("glossary", glossary());
        model.put("trend", trend(run));
        return model;
    }

    /**
     * 概览卡片：把“一眼就该看到的东西”从表里提出来。
     */
    private static List<Map<String, Object>> cards(Run run) {
        List<Map<String, Object>> cards = new ArrayList<>();
        if (!run.rows().isEmpty()) {
            List<BenchResult> results = run.rows().stream().map(Row::result).toList();
            BenchResult peak = results.get(0);
            for (BenchResult result : results) {
                if (result.throughputPerSec() > peak.throughputPerSec()) {
                    peak = result;
                }
            }
            long distinctWindows = results.stream().map(BenchResult::window).distinct().count();
            if (distinctWindows > 1) {
                BenchResult.SweepConclusion conclusion = BenchResult.conclude(results, 95);
                peak = conclusion.peak();
                boolean plateau = conclusion.plateauReached();
                card(cards, bi("档位数", "Profiles"), same(String.valueOf(results.size())),
                        bi("本次跑了几档（每档一个独立 JVM）", "How many profiles this run covered (each in its own JVM)"), null);
                card(cards, bi("峰值吞吐", "Peak throughput"),
                        same(fmt(peak.throughputPerSec()) + " msg/s"),
                        bi("窗口 " + peak.window(), "window " + peak.window()), null);
                card(cards, bi("是否到平台期", "Plateau reached"),
                        bi(plateau ? "是" : "否", plateau ? "Yes" : "No"),
                        plateau ? bi("再加窗口吞吐也不再涨", "A larger window will not raise throughput")
                                : bi("曲线仍在上升：最大窗口仍不够，别把峰值当上限",
                                     "The curve is still rising: the largest window is not enough; do not treat the peak as the ceiling"),
                        plateau ? "ok" : "warn");
                if (conclusion.recommended() != null) {
                    BenchResult recommended = conclusion.recommended();
                    card(cards,
                            plateau ? bi("推荐窗口", "Recommended window")
                                    : bi("已测范围内最小可接受窗口", "Smallest acceptable window within the tested range"),
                            same(String.valueOf(recommended.window())),
                            bi("吞吐 " + fmt(recommended.throughputPerSec()) + " msg/s = 峰值的 "
                                            + fmt(recommended.throughputPerSec() * 100.0d / peak.throughputPerSec()) + "%",
                                    "throughput " + fmt(recommended.throughputPerSec()) + " msg/s = "
                                            + fmt(recommended.throughputPerSec() * 100.0d / peak.throughputPerSec()) + "% of peak"),
                            null);
                }
            } else {
                card(cards, bi("测量档位数", "Measurements"), same(String.valueOf(results.size())),
                        bi("同一个窗口下的 " + results.size() + " 次测量（窗口 " + peak.window() + "）",
                                results.size() + " measurements at the same window (" + peak.window() + ")"), null);
                card(cards, bi("峰值吞吐", "Peak throughput"), same(fmt(peak.throughputPerSec()) + " msg/s"),
                        bi("测量中的最好一次（同一窗口，差异来自额度/负载）",
                                "Best measurement (same window; differences come from permits/load)"), null);
            }
            double cpu = results.stream().mapToDouble(BenchResult::processCpuMaxPercent).max().orElse(-1.0d);
            card(cards, bi("进程 CPU 峰值", "Peak process CPU"),
                    same(cpu < 0 ? "n/a" : fmt(cpu) + " %"),
                    cpu >= 90.0d ? bi("已接近打满：加窗口不会涨吞吐、只会抬高 P99",
                                    "Nearly saturated: a larger window will not raise throughput, only P99")
                            : (cpu < 60.0d ? bi("远未打满：瓶颈大概率不在 CPU",
                                            "Far from saturated: the bottleneck is probably not CPU")
                                    : bi("尚未打满", "Not saturated yet")),
                    cpu >= 90.0d ? "bad" : null);
            long rejected = results.stream().mapToLong(BenchResult::rejected).sum();
            card(cards, bi("背压拒绝合计", "Total backpressure rejections"), same(String.valueOf(rejected)),
                    rejected > 0
                            ? bi("提交速率超过消费能力：这些档位的吞吐不是“能力”，是“被拒的量”",
                                 "Submission rate exceeds consumption: these throughputs are not capacity, they are the rejected amount")
                            : bi("正常水位（没有触发背压）", "Normal level (no backpressure)"),
                    rejected > 0 ? "bad" : "ok");
            long incomplete = results.stream().filter(BenchResult::incomplete).count();
            if (incomplete > 0) {
                card(cards, bi("超时未跑完", "Incomplete (timed out)"),
                        bi(incomplete + " 档", incomplete + " profiles"),
                        bi("这些档位的数字只是“跑了多久算多久”，不能当稳定值",
                                "These profiles only reflect how long they ran; do not treat them as stable"),
                        "bad");
            }
        }
        adviceCards(cards, run);
        if (run.table("capacity").isPresent()) {
            Table capacity = run.table("capacity").get();
            if (!capacity.rows().isEmpty()) {
                List<String> last = split(capacity.rows().get(capacity.rows().size() - 1));
                if (last.size() >= 7) {
                    card(cards, bi("实测边界", "Measured boundary"),
                            bi(last.get(1) + " 个玩家", last.get(1) + " players"),
                            bi("最大的“干净”档位", "Largest clean profile"), "ok");
                    card(cards, bi("退化起点", "Degradation point"),
                            bi(last.get(2) + " 个玩家", last.get(2) + " players"),
                            bi("最小的“不干净”档位", "Smallest unclean profile"), "bad");
                    card(cards, bi("建议承载量", "Recommended capacity"),
                            bi(last.get(3) + " 个玩家", last.get(3) + " players"),
                            bi("实测边界 × 安全系数（默认 0.7）", "Measured boundary x safety factor (0.7 by default)"), null);
                    card(cards, bi("档位数", "Profiles"), same(last.get(4)),
                            bi("本次扫描的玩家数档位个数", "How many player-count profiles this sweep covered"), null);
                }
            }
        }
        if (run.table("fleet").isPresent() && !run.table("fleet").get().rows().isEmpty()) {
            Table fleet = run.table("fleet").get();
            String newest = fleet.rows().get(fleet.rows().size() - 1);
            List<String> cells = split(newest);
            if (cells.size() >= 16) {
                card(cards, bi("本轮判定", "Verdict"), same(cells.get(15)),
                        bi("clean / DEGRADED / DEGRADED(前提)", "clean / DEGRADED / DEGRADED(precondition)"),
                        verdictClass(cells.get(15)));
                card(cards, bi("峰值在线", "Peak online"),
                        bi(cells.get(3) + " 个玩家", cells.get(3) + " players"),
                        bi("承载量按峰值算，不是按配置的玩家数",
                                "Capacity is computed from peak online, not from configured players"), null);
                card(cards, bi("吞吐", "Throughput"),
                        bi(cells.get(5) + " 请求/秒", cells.get(5) + " req/s"),
                        bi("脚本 " + cells.get(2), "script " + cells.get(2)), null);
                card(cards, bi("业务延迟 P99", "Business latency P99"),
                        same(cells.get(8) + " ms"),
                        same("p95 = " + cells.get(7) + " ms"), null);
            }
        }
        return cards;
    }

    /**
     * 模块额度建议的概览卡片：把“总额度需求 vs 窗口”一眼摆出来。
     */
    private static void adviceCards(List<Map<String, Object>> cards, Run run) {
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
        card(cards, bi("建议模块数", "Modules advised"), same(String.valueOf(advice.rows().size())),
                bi("本次给建议的模块", "Modules advised in this run"), null);
        card(cards, bi("平均并发需求", "Average concurrency demand"), same(String.valueOf(demandSum)),
                bi("Σ λᵢ × Sᵢ —— 这才是“窗口够不够”的判据（超过窗口就一定互相挤占）",
                        "sum(lambda_i x S_i) - this is the criterion for whether the window is sufficient (above it they must squeeze each other)"),
                null);
        card(cards, bi("分配额度合计", "Total allocated permits"), same(String.valueOf(grantedSum)),
                bi("需求合计 " + needSum + "；额度之和大于窗口只说明它们不能同时到上限",
                        "total demand " + needSum + "; a permit sum above the window only means they cannot all reach their limits at once"),
                null);
        if (queuing > 0) {
            card(cards, bi("会被削到排队", "Will be queued"),
                    bi(queuing + " 个", String.valueOf(queuing)),
                    bi("窗口连最低可用额度都装不下：必须提高窗口，削额度解决不了",
                            "The window cannot even hold the minimum usable permits: raise the window; trimming permits will not help"),
                    "bad");
        } else if (needSum > grantedSum) {
            card(cards, bi("削减了余量", "Headroom reduced"),
                    bi((needSum - grantedSum) + " 额度", (needSum - grantedSum) + " permits"),
                    bi("仍在最低可用额度之上（不会排队）；流量涨过余量时需提高窗口",
                            "Still above the minimum usable permits (no queueing); raise the window once traffic exceeds headroom"),
                    "warn");
        }
        if (cpuSaturated > 0) {
            card(cards, bi("CPU 饱和模块", "CPU-saturated modules"),
                    bi(cpuSaturated + " 个", String.valueOf(cpuSaturated)),
                    bi("这些模块加额度没用：要先降 CPU 或把它拆出去",
                            "More permits will not help these modules: lower CPU or split them out first"),
                    "warn");
        }
    }

    private static Map<String, Object> actor(Run run) {
        if (run.rows().isEmpty()) {
            return null;
        }
        List<Map<String, Object>> columns = new ArrayList<>();
        for (Col col : ACTOR_COLUMNS) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("label", bi(col.zh(), col.en()));
            c.put("numeric", col.numeric());
            Optional<MetricGlossary.Entry> entry = MetricGlossary.find(col.glossaryKey());
            if (entry.isPresent()) {
                MetricGlossary.Entry e = entry.get();
                MetricGlossary.En en = MetricGlossary.english(e.name());
                c.put("tip", bi(e.meaning() + " 怎么读：" + e.howToRead(),
                        en.meaning() + " How to read: " + en.howToRead()));
                c.put("anchor", anchor(e.name()));
            } else {
                c.put("tip", null);
                c.put("anchor", null);
            }
            columns.add(c);
        }
        List<List<Object>> rows = new ArrayList<>();
        for (Row row : run.rows()) {
            List<Object> cells = new ArrayList<>();
            for (Col col : ACTOR_COLUMNS) {
                cells.add(col.value().apply(row));
            }
            rows.add(cells);
        }
        Map<String, Object> actor = new LinkedHashMap<>();
        actor.put("columns", columns);
        actor.put("rows", rows);
        return actor;
    }

    private static List<Map<String, Object>> tables(Run run) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Table table : run.tables()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("name", table.name());
            t.put("title", tableTitle(table.name()));
            t.put("columns", columns(split(table.header())));
            t.put("rows", table.rows().stream().map(HtmlReport::split).toList());
            out.add(t);
        }
        return out;
    }

    private static List<Map<String, Object>> columns(List<String> header) {
        List<Map<String, Object>> columns = new ArrayList<>();
        for (String name : header) {
            Map<String, Object> c = new LinkedHashMap<>();
            Optional<MetricGlossary.Entry> entry = MetricGlossary.find(name);
            if (entry.isPresent()) {
                MetricGlossary.Entry e = entry.get();
                MetricGlossary.En en = MetricGlossary.english(e.name());
                c.put("label", bi(e.title(), en.title()));
                c.put("tip", bi(e.meaning() + " 怎么读：" + e.howToRead(),
                        en.meaning() + " How to read: " + en.howToRead()));
                c.put("anchor", anchor(e.name()));
            } else {
                c.put("label", bi(name, name));
                c.put("tip", null);
                c.put("anchor", null);
            }
            c.put("numeric", false);
            columns.add(c);
        }
        return columns;
    }

    private static List<Map<String, Object>> texts(Run run) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Text text : run.texts()) {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("title", text.title());
            t.put("text", text.text());
            out.add(t);
        }
        return out;
    }

    private static List<Map<String, Object>> steps(Run run) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Step step : run.steps()) {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("time", step.time());
            s.put("kind", step.kind());
            s.put("label", step.label());
            s.put("detail", step.detail());
            out.add(s);
        }
        return out;
    }

    private static List<Map<String, Object>> glossary() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (MetricGlossary.Entry entry : MetricGlossary.all()) {
            MetricGlossary.En en = MetricGlossary.english(entry.name());
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("name", entry.name());
            g.put("anchor", anchor(entry.name()));
            g.put("title", bi(entry.title(), en.title()));
            g.put("meaning", bi(entry.meaning(), en.meaning()));
            g.put("howToRead", bi(entry.howToRead(), en.howToRead()));
            out.add(g);
        }
        return out;
    }

    /**
     * 跨运行趋势：Actor 侧按“档位 + 负载”过滤后再聚合到“每个时间戳一行”。
     */
    private static Map<String, Object> trend(Run run) {
        Map<String, Object> trend = new LinkedHashMap<>();
        List<List<Object>> actorRows = actorTrendRows(run);
        if (!actorRows.isEmpty()) {
            Map<String, Object> actor = new LinkedHashMap<>();
            actor.put("columns", List.of(
                    plainColumn("时间", "Time", false),
                    plainColumn("档位数", "Profiles", true),
                    plainColumn("峰值吞吐", "Peak throughput", true),
                    plainColumn("峰值窗口", "Peak window", true),
                    plainColumn("备注", "Note", false)));
            actor.put("rows", actorRows);
            trend.put("actor", actor);
        }
        List<Map<String, Object>> tables = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : tableTrends(run).entrySet()) {
            Table table = run.table(entry.getKey()).orElse(null);
            if (table == null) {
                continue;
            }
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("key", entry.getKey());
            t.put("title", tableTitle(entry.getKey()));
            t.put("columns", columns(split(table.header())));
            t.put("rows", entry.getValue().stream().map(HtmlReport::split).toList());
            tables.add(t);
        }
        if (!tables.isEmpty()) {
            trend.put("tables", tables);
        }
        return trend.isEmpty() ? null : trend;
    }

    private static List<List<Object>> actorTrendRows(Run run) {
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
                        parseDouble(cell(cells, rejectedAt)) > 0 ? "1" : ""});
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
                    aggregate[3] = "1";
                }
            }
        }
        List<Map.Entry<String, String[]>> entries = new ArrayList<>(perRun.entrySet());
        List<List<Object>> rows = new ArrayList<>();
        int from = Math.max(0, entries.size() - TREND_LIMIT);
        for (int i = entries.size() - 1; i >= from; i--) {
            Map.Entry<String, String[]> entry = entries.get(i);
            List<Object> row = new ArrayList<>();
            row.add(entry.getKey());
            row.add(entry.getValue()[0]);
            row.add(entry.getValue()[1]);
            row.add(entry.getValue()[2]);
            row.add("1".equals(entry.getValue()[3])
                    ? bi("含背压拒绝", "with backpressure rejections") : "");
            rows.add(row);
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

    // ======================================================================
    // 辅助
    // ======================================================================

    /**
     * Actor 结果表的列定义。
     * <p>
     * 不直接复用 {@link BenchResult#header()}：控制台表头为对齐用了缩写（{@code peakRun}），
     * 而 HTML 更在意“与词典的名字一致、可点击”，所以这里显式列一遍，
     * 并通过 {@code glossaryKey} 指回词典里的规范名（对不上就是报告有缺口）。
     */
    private record Col(String zh, String en, String glossaryKey, Function<Row, Object> value, boolean numeric) {
    }

    private static final List<Col> ACTOR_COLUMNS = List.of(
            new Col("窗口", "Window", "window", r -> String.valueOf(r.result().window()), true),
            new Col("档位", "Profile", "profile", r -> blankIfNull(r.profile()), false),
            new Col("负载", "Load", "adapter", r -> blankIfNull(r.adapter()), false),
            new Col("提交", "Submitted", "messages", r -> String.valueOf(r.result().messages()), true),
            new Col("完成", "Completed", "completed", r -> String.valueOf(r.result().completed()), true),
            new Col("拒绝", "Rejected", "rejected", r -> String.valueOf(r.result().rejected()), true),
            new Col("吞吐 msg/s", "Throughput msg/s", "throughput", r -> fmt(r.result().throughputPerSec()), true),
            new Col("CPU %", "CPU %", "cpu%", r -> r.result().processCpuMaxPercent() < 0.0d
                    ? "n/a" : fmt(r.result().processCpuMaxPercent()), true),
            new Col("服务P50 us", "Service P50 us", "svcP50us", r -> r.result().serviceTimingAvailable()
                    ? String.valueOf(r.result().serviceP50Us()) : "n/a", true),
            new Col("服务P99 us", "Service P99 us", "svcP99us", r -> r.result().serviceTimingAvailable()
                    ? String.valueOf(r.result().serviceP99Us()) : "n/a", true),
            new Col("排队P99 ms", "Queue P99 ms", "queueP99ms", r -> String.valueOf(r.result().queueP99Ms()), true),
            new Col("端到端P50 ms", "End-to-end P50 ms", "e2eP50ms", r -> String.valueOf(r.result().e2eP50Ms()), true),
            new Col("端到端P99 ms", "End-to-end P99 ms", "e2eP99ms", r -> String.valueOf(r.result().e2eP99Ms()), true),
            new Col("在途峰值", "Peak in flight", "peakRunning", r -> String.valueOf(r.result().peakRunning()), true),
            new Col("备注", "Note", "note", HtmlReport::rowNote, false));

    /**
     * 备注列：把“这一行有没有问题”直接写在行里，而不是让人回头翻 notes。
     */
    private static Map<String, String> rowNote(Row row) {
        StringBuilder zh = new StringBuilder(blankIfNull(row.note()));
        StringBuilder en = new StringBuilder(blankIfNull(row.note()));
        if (row.result().incomplete()) {
            appendNote(zh, en, "超时未跑完（数字不完整）", "incomplete (timed out; numbers are partial)");
        }
        if (row.result().profileMismatchSuspected()) {
            appendNote(zh, en, "疑似档位不符（邮箱数为 0 但已完成消息）",
                    "possible profile mismatch (0 mailboxes but completed messages)");
        }
        if (row.result().peakSampleTooCoarse()) {
            appendNote(zh, en, "在途峰值采样不到（负载并发深度不足）",
                    "peak in-flight not sampled (load concurrency too shallow)");
        }
        return bi(zh.toString(), en.toString());
    }

    private static void appendNote(StringBuilder zh, StringBuilder en, String zhText, String enText) {
        if (zh.length() > 0) {
            zh.append("；");
        }
        if (en.length() > 0) {
            en.append("; ");
        }
        zh.append(zhText);
        en.append(enText);
    }

    private static Map<String, String> tableTitle(String name) {
        return switch (name) {
            case "fleet" -> bi("逐档位舰队结果", "Per-profile fleet results");
            case "capacity" -> bi("承载量扫描结论", "Capacity sweep conclusion");
            case "moduleAdvice" -> bi("模块额度建议", "Module permit advice");
            default -> bi(name, name);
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

    private static Map<String, String> bi(String zh, String en) {
        Map<String, String> text = new LinkedHashMap<>();
        text.put("zh", zh);
        text.put("en", en);
        return text;
    }

    private static Map<String, String> same(String text) {
        return bi(text, text);
    }

    private static Map<String, Object> plainColumn(String zh, String en, boolean numeric) {
        Map<String, Object> column = new LinkedHashMap<>();
        column.put("label", bi(zh, en));
        column.put("numeric", numeric);
        column.put("tip", null);
        column.put("anchor", null);
        return column;
    }

    private static void card(List<Map<String, Object>> cards, Map<String, String> title,
                             Map<String, String> value, Map<String, String> note, String tone) {
        Map<String, Object> card = new LinkedHashMap<>();
        card.put("title", title);
        card.put("value", value);
        card.put("note", note);
        card.put("tone", tone == null ? "" : tone);
        cards.add(card);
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

    private static String htmlEscape(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static String resource(String path) {
        try (InputStream in = HtmlReport.class.getResourceAsStream(path)) {
            if (in == null) {
                throw new IllegalStateException("缺少报告资源：" + path
                        + "（打包时漏了 src/main/resources？）");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("读取报告资源失败：" + path, e);
        }
    }

    // ======================================================================
    // JSON（只覆盖报告模型用到的类型）
    // ======================================================================

    private static String json(Object value) {
        StringBuilder out = new StringBuilder(32768);
        writeJson(out, value);
        return out.toString();
    }

    private static void writeJson(StringBuilder out, Object value) {
        if (value == null) {
            out.append("null");
            return;
        }
        if (value instanceof String text) {
            writeJsonString(out, text);
            return;
        }
        if (value instanceof Number || value instanceof Boolean) {
            out.append(value);
            return;
        }
        if (value instanceof Map<?, ?> map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeJsonString(out, String.valueOf(entry.getKey()));
                out.append(':');
                writeJson(out, entry.getValue());
            }
            out.append('}');
            return;
        }
        if (value instanceof Iterable<?> iterable) {
            out.append('[');
            boolean first = true;
            for (Object item : iterable) {
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeJson(out, item);
            }
            out.append(']');
            return;
        }
        writeJsonString(out, String.valueOf(value));
    }

    private static void writeJsonString(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '<' -> out.append("\\u003c");
                case '>' -> out.append("\\u003e");
                case '&' -> out.append("\\u0026");
                case '\u2028' -> out.append("\\u2028");
                case '\u2029' -> out.append("\\u2029");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }
}
