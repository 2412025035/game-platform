package com.zyd.game.windowbench;

import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * HTML 报告的回归：这类“生成给人看的文件”的代码最容易悄悄退化 ——
 * 少一节、列没注解、值没转义，都不会抛异常，只有打开文件才发现。
 * <p>
 * 报告由 Vue 在浏览器里渲染，所以断言分成两层：
 * <ul>
 *   <li><b>数据层</b>：内联 JSON 里的列注解、词典条目、趋势过滤、卡片取值；</li>
 *   <li><b>外壳层</b>：Vue 与样式内联、无外部资源、有 noscript 提示、语言/主题开关存在。</li>
 * </ul>
 */
public class HtmlReportTest {

    @Test
    public void everyActorColumnCarriesItsOwnAnnotation() {
        String html = HtmlReport.render(runWithOneRow(List.of()));

        int actorStart = html.indexOf("\"actor\":{");
        int tablesStart = html.indexOf("\"tables\":");
        assertTrue("必须渲染 actor 表", actorStart > 0 && tablesStart > actorStart);
        String actor = html.substring(actorStart, tablesStart);

        assertFalse("actor 表的每一列都必须带注解（tip 不能是 null）: " + actor, actor.contains("\"tip\":null"));
        assertTrue("注解要能跳进词典（锚点 m-*）", actor.contains("\"anchor\":\"m-window\""));
        assertTrue(actor.contains("\"anchor\":\"m-throughput\""));
        assertTrue("注解文本要取词典里的“是什么”",
                actor.contains(MetricGlossary.find("throughput").orElseThrow().meaning()));
    }

    @Test
    public void glossaryListsEveryEntryInBothLanguages() {
        String html = HtmlReport.render(runWithOneRow(List.of()));

        assertEquals("词典章节必须覆盖 MetricGlossary 的全部条目（否则表头会指向不存在的锚点）",
                MetricGlossary.all().size(), countOccurrences(html, "\"howToRead\":{"));
        for (MetricGlossary.Entry entry : MetricGlossary.all()) {
            assertTrue("词典缺少条目 " + entry.name(), html.contains("\"name\":\"" + entry.name() + "\""));
            assertTrue("条目缺少英文标题 " + entry.name(),
                    html.contains(MetricGlossary.english(entry.name()).title()));
        }
    }

    @Test
    public void dataIsJsonEscaped() {
        String html = HtmlReport.render(withNote("<script>alert(1)</script> & \"x\""));

        assertFalse("原始尖括号绝不能进 HTML（会被当成标签）", html.contains("<script>alert(1)</script>"));
        assertTrue("应转义成 JSON 的 \\u003c / \\u0026 / \\\"",
                html.contains("\\u003cscript\\u003ealert(1)\\u003c/script\\u003e \\u0026 \\\"x\\\""));
    }

    @Test
    public void reportIsSelfContainedButUsesInlineVue() {
        String html = HtmlReport.render(runWithOneRow(List.of()));

        assertFalse("不能引用外部脚本", html.contains("<script src"));
        assertFalse("不能引用外部样式", html.contains("<link"));
        assertFalse("不能 @import 外部样式", html.contains("@import"));
        assertFalse("不能有外部资源 url", html.contains("url(http"));
        assertTrue("CSS 必须内联", html.contains("<style>"));
        assertTrue("Vue 运行时必须内联", html.contains("var Vue="));
        assertTrue("报告应用与数据必须内联", html.contains("id=\"wb-data\"") && html.contains("wb-app"));
        assertTrue("脚本不可用时要有提示", html.contains("<noscript>"));
    }

    @Test
    public void languageAndThemeSwitchersAreWired() {
        String html = HtmlReport.render(runWithOneRow(List.of()));

        assertTrue("语言开关必须存在", html.contains("data-lang-btn"));
        assertTrue("语言选择要持久化", html.contains("windowbench.report.lang"));
        assertTrue("主题选择要持久化", html.contains("windowbench.report.theme"));
        assertTrue("主题要跟随系统偏好", html.contains("prefers-color-scheme"));
    }

    @Test
    public void emptyRunStillRendersMetaAndGlossary() {
        HtmlReport.Run empty = new HtmlReport.Run("single", "2026-01-01 00:00:00",
                List.of("命令      : single"), List.of(), List.of(), List.of(), List.of(),
                null, List.of(), List.of(), List.of(), Map.of());
        String html = HtmlReport.render(empty);

        assertTrue("没有测量行时不该编出 actor 表", html.contains("\"actor\":null"));
        assertTrue("元信息必须在", html.contains("\"meta\":["));
        assertTrue("词典必须在（没有数字也该能查指标含义）", html.contains("\"glossary\":["));
    }

    /**
     * 趋势只统计“同档位 + 同负载”：不同档位/不同负载的吞吐没有可比性，
     * 混进同一张表会得出“昨天更快”这种无法解释的结论。
     */
    @Test
    public void trendKeepsOnlySameProfileAndAdapter() {
        List<String> history = List.of(
                historyRow("2026-01-01 10:00:00", "NORMAL", "内置模拟负载", 64, 1000.0d, 0),
                historyRow("2026-01-01 10:00:00", "NORMAL", "内置模拟负载", 128, 2000.0d, 3),
                historyRow("2026-01-02 10:00:00", "CRITICAL", "内置模拟负载", 64, 9999.0d, 0),
                historyRow("2026-01-03 10:00:00", "NORMAL", "MyActorLoad", 64, 8888.0d, 0));
        String html = HtmlReport.render(runWithOneRow(history));

        int at = html.indexOf("\"trend\":");
        assertTrue("必须渲染趋势", at > 0);
        String trend = html.substring(at);
        assertTrue("同档位同负载的那次运行要在（峰值 2000.00、窗口 128、档位数 2）: " + trend,
                trend.contains("\"2026-01-01 10:00:00\",\"2\",\"2000.00\",\"128\""));
        assertTrue("该次运行里出现过背压拒绝，要标出来", trend.contains("with backpressure rejections"));
        assertFalse("别的档位的数字不能混进来: " + trend, trend.contains("9999.00"));
        assertFalse("别的负载的数字不能混进来: " + trend, trend.contains("8888.00"));
    }

    /**
     * 模块额度建议的概览卡片：最该先看到的两个数是“分配额度合计”与“谁被削到排队”。
     */
    @Test
    public void adviceCardsSummarizeAllocationAndQueuing() {
        HtmlReport.Run run = withAdviceTable(
                "模块\t目标QPS\t服务时长ms\t并发需求\t理论额度\t实测拐点\t需求额度\t分配额度\t削减\t保障\t负载性质\t依据",
                "queue-first\t50000\t5.00\t250\t310\t192\t192\t192\t\t优先保障\t排队主导（IO 阻塞型）\t依据",
                "cpu-bound\t5000\t5.00\t25\t26\t192\t192\t96\t会排队\t可压缩\tCPU 饱和（峰值 95.00%）\t依据");

        String html = HtmlReport.render(run);
        assertTrue("要显示分配额度合计（288）", html.contains("分配额度合计"));
        assertTrue("分配合计应为 192 + 96", html.contains("\"value\":{\"zh\":\"288\",\"en\":\"288\"}"));
        assertTrue("要显示平均并发需求（275）—— 这是窗口够不够的判据", html.contains("平均并发需求"));
        assertTrue("并发需求合计应为 250 + 25", html.contains("\"value\":{\"zh\":\"275\",\"en\":\"275\"}"));
        assertTrue("有人会排队时必须用最高级别提示", html.contains("会被削到排队"));
        assertTrue("CPU 饱和模块要单独提示（加额度没用）", html.contains("CPU 饱和模块"));
    }

    /**
     * 窗口够用时不该出现“会排队”或“削减余量”的卡片 —— 卡片是结论，不是模板。
     */
    @Test
    public void adviceCardsStayQuietWhenNothingIsCut() {
        HtmlReport.Run run = withAdviceTable(
                "模块\t目标QPS\t服务时长ms\t并发需求\t理论额度\t实测拐点\t需求额度\t分配额度\t削减\t保障\t负载性质\t依据",
                "only\t5000\t5.00\t25\t26\t16\t26\t26\t\t常规\t服务时长主导\t依据");

        String html = HtmlReport.render(run);
        assertTrue(html.contains("分配额度合计"));
        assertFalse("没有削减就不该出现这两张卡片", html.contains("会被削到排队") || html.contains("削减了余量"));
    }

    private static HtmlReport.Run withAdviceTable(String header, String... rows) {
        HtmlReport.Run base = runWithOneRow(List.of());
        HtmlReport.Table table = new HtmlReport.Table("moduleAdvice", header, List.of(rows));
        return new HtmlReport.Run(base.command(), base.startedAt(), base.metaLines(), base.rows(),
                List.of(table), base.texts(), base.steps(), base.conclusion(), base.preconditions(),
                base.historyHeader(), base.historyRows(), base.tableHistory());
    }

    private static String historyRow(String timestamp, String profile, String adapter,
                                     int window, double throughput, int rejected) {
        return String.join("\t", timestamp, "sweep", profile, adapter,
                String.valueOf(window), "500", "20000", "20000", String.valueOf(rejected),
                fmt(throughput), "10", "20", "64", "50.0", "sweep");
    }

    private static String fmt(double value) {
        return String.format(java.util.Locale.ROOT, "%.2f", value);
    }

    private static HtmlReport.Run runWithOneRow(List<String> historyRows) {
        HtmlReport.Row row = new HtmlReport.Row("sweep", "NORMAL", "内置模拟负载", sampleResult());
        return new HtmlReport.Run("sweep", "2026-01-01 10:00:00",
                List.of("命令      : sweep", "日志框架  : log4j2（异步 AsyncAppender(blocking=false)）"),
                List.of(row),
                List.of(new HtmlReport.Table("fleet", "玩家数\t判定", List.of("30\tclean"))),
                List.of(new HtmlReport.Text("单档位详细结果", "峰值在线 30 / 30")),
                List.of(new HtmlReport.Step("2026-01-01 10:00:00", "result", "30", "峰值在线 30")),
                "峰值吞吐  : 50000.00 msg/s（窗口 64）", List.of("窗口口径：Little's Law。"),
                List.of("timestamp", "command", "profile", "adapter", "window", "actors", "messages",
                        "completed", "rejected", "throughput", "e2eP50ms", "e2eP99ms", "peakRunning",
                        "cpuPercent", "note"),
                historyRows, Map.of());
    }

    /** 只替换 note，其它输入不变（用来验证“数据里的特殊字符会被转义”）。 */
    private static HtmlReport.Run withNote(String note) {
        HtmlReport.Run base = runWithOneRow(List.of());
        HtmlReport.Row row = new HtmlReport.Row(note, "NORMAL", "内置模拟负载", sampleResult());
        return new HtmlReport.Run(base.command(), base.startedAt(), base.metaLines(), List.of(row),
                base.tables(), base.texts(), base.steps(), base.conclusion(), base.preconditions(),
                base.historyHeader(), base.historyRows(), base.tableHistory());
    }

    private static BenchResult sampleResult() {
        return new BenchResult(
                64, 256, 20000, 20000, 20000, 0, false,
                1000.0d, 50000.0d,
                101L, 909L, 7L, 77L, 5L, 55L, 555L,
                64, 17.8d, 256, true, "NORMAL running=64");
    }

    private static int countOccurrences(String text, String needle) {
        int count = 0;
        int index = text.indexOf(needle);
        while (index >= 0) {
            count++;
            index = text.indexOf(needle, index + needle.length());
        }
        return count;
    }
}
