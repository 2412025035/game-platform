package com.zyd.game.windowbench;

import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * HTML 报告的回归：这类"生成给人看的文件"的代码最容易悄悄退化 ——
 * 少一节、列没注解、值没转义，都不会抛异常，只有打开文件才发现。
 * <p>
 * 所以这里对渲染结果做断言，且断言的是"约定"而不是"当前实现"：
 * <ul>
 *   <li>表头列名必须带注解（注解来自 {@link MetricGlossary}，新列没登记就会被这里挡住）；</li>
 *   <li>数据必须转义（列值可能来自业务返回值与异常消息）；</li>
 *   <li>自包含（无脚本、无外部资源）—— 留底要能被拷走离线打开；</li>
 *   <li>跨运行趋势必须按"档位 + 负载"过滤（不同负载的数字不可混比）。</li>
 * </ul>
 */
public class HtmlReportTest {

    @Test
    public void everyActorColumnCarriesItsOwnAnnotation() {
        String html = HtmlReport.render(runWithOneRow(List.of()));

        String actorTable = html.substring(html.indexOf("<h2>逐档位结果</h2>"));
        // 去掉 <thead> 才能按 "<th" 计数：它本身也以 "<th" 开头（第一版就是这样多数了一个）。
        actorTable = actorTable.substring(0, actorTable.indexOf("</thead>")).replace("<thead>", "");
        int headers = countOccurrences(actorTable, "<th");
        int annotated = countOccurrences(actorTable, "<th title=");
        assertEquals("逐档位表的每一列都必须带注解（新列要在 MetricGlossary 里登记）: " + actorTable,
                headers, annotated);
        assertFalse("不能有没注解的列（等价于该列还没写进词典）: " + actorTable,
                actorTable.contains("<th>"));
        assertTrue("注解要能跳进词典（锚点 m-*）: " + actorTable, actorTable.contains("href=\"#m-"));
        assertTrue("注解文本要取词典里的“是什么”: " + actorTable,
                actorTable.contains(MetricGlossary.find("throughput").orElseThrow().meaning()));
    }

    @Test
    public void glossarySectionListsEveryEntry() {
        String html = HtmlReport.render(runWithOneRow(List.of()));
        assertEquals("词典章节必须覆盖 MetricGlossary 的全部条目（否则表头会指向不存在的锚点）",
                MetricGlossary.all().size(), countOccurrences(html, "<tr id=\"m-"));
        for (MetricGlossary.Entry entry : MetricGlossary.all()) {
            assertTrue("词典缺少条目 " + entry.name(), html.contains(">" + entry.name() + "</code>"));
        }
    }

    @Test
    public void dataIsHtmlEscaped() {
        String html = HtmlReport.render(withNote("<script>alert(1)</script> & \"x\""));

        assertFalse("原始尖括号绝不能进 HTML（会被当成标签）", html.contains("<script>alert(1)</script>"));
        assertTrue("应转义为实体", html.contains("&lt;script&gt;alert(1)&lt;/script&gt; &amp; &quot;x&quot;"));
    }

    @Test
    public void reportIsSelfContained() {
        String html = HtmlReport.render(runWithOneRow(List.of()));
        assertFalse("不能有脚本：留底要能在任何环境打开", html.contains("<script"));
        assertFalse("不能引用外部样式/资源（离线会静默变成无样式纯文本）", html.contains("http://"));
        assertFalse(html.contains("https://"));
        assertTrue("CSS 必须内联", html.contains("<style>"));
    }

    @Test
    public void emptyRunStillRendersMetaAndGlossary() {
        HtmlReport.Run empty = new HtmlReport.Run("single", "2026-01-01 00:00:00",
                List.of("命令      : single"), List.of(), List.of(), List.of(), List.of(),
                null, List.of(), List.of(), List.of(), Map.of());
        String html = HtmlReport.render(empty);
        assertTrue("没有测量行时不该编出结果表", !html.contains("逐档位结果"));
        assertTrue("元信息必须在", html.contains("运行元信息"));
        assertTrue("词典必须在（没有数字也该能查指标含义）", html.contains("指标词典"));
    }

    /**
     * 趋势只统计"同档位 + 同负载"：不同档位/不同负载的吞吐没有可比性，
     * 混进同一张表会得出"昨天更快"这种无法解释的结论。
     */
    @Test
    public void trendKeepsOnlySameProfileAndAdapter() {
        List<String> history = List.of(
                historyRow("2026-01-01 10:00:00", "GLOBAL", "内置模拟负载", 64, 1000.0d, 0),
                historyRow("2026-01-01 10:00:00", "GLOBAL", "内置模拟负载", 128, 2000.0d, 3),
                historyRow("2026-01-02 10:00:00", "SWORN", "内置模拟负载", 64, 9999.0d, 0),
                historyRow("2026-01-03 10:00:00", "GLOBAL", "MyActorLoad", 64, 8888.0d, 0));
        String html = HtmlReport.render(runWithOneRow(history));

        String trend = html.substring(html.indexOf("<h2>跨运行趋势</h2>"));
        assertTrue("同档位同负载的那次运行要在（峰值应取该次运行的最大吞吐 2000.0）",
                trend.contains("2000.0"));
        assertTrue("该次运行里出现过背压拒绝，要标出来", trend.contains("含背压拒绝"));
        assertTrue("档位数要聚合到一次运行（那次有 2 档）", trend.contains(">2<"));
        assertFalse("别的档位的数字不能混进来: " + trend, trend.contains("9999.0"));
        assertFalse("别的负载的数字不能混进来: " + trend, trend.contains("8888.0"));
    }

    /**
     * 模块额度建议的概览卡片：最该先看到的两个数是"分配额度合计"与"谁被削到排队"。
     * <p>
     * 卡片取值必须来自 {@code moduleAdvice} 表（而不是重新算一遍），否则报告里的表与卡片会打架。
     */
    @Test
    public void adviceCardsSummarizeAllocationAndQueuing() {
        HtmlReport.Run run = withAdviceTable(
                "模块\t目标QPS\t服务时长ms\t并发需求\t理论额度\t实测拐点\t需求额度\t分配额度\t削减\t保障\t负载性质\t依据",
                "queue-first\t50000\t5.00\t250\t310\t192\t192\t192\t\t优先保障\t排队主导（IO 阻塞型）\t依据",
                "cpu-bound\t5000\t5.00\t25\t26\t192\t192\t96\t会排队\t可压缩\tCPU 饱和（峰值 95.00%）\t依据");

        String html = HtmlReport.render(run);
        assertTrue("要显示分配额度合计（288）", html.contains("分配额度合计"));
        assertTrue("分配合计应为 192 + 96", html.contains(">288<"));
        assertTrue("要显示平均并发需求（275）—— 这是窗口够不够的判据", html.contains("平均并发需求"));
        assertTrue("并发需求合计应为 250 + 25", html.contains(">275<"));
        assertTrue("有人会排队时必须用最高级别提示", html.contains("会被削到排队"));
        assertTrue("CPU 饱和模块要单独提示（加额度没用）", html.contains("CPU 饱和模块"));
    }

    /**
     * 窗口够用时不该出现"会排队"或"削减余量"的卡片 —— 卡片是结论，不是模板。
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
        HtmlReport.Row row = new HtmlReport.Row("sweep", "GLOBAL", "内置模拟负载", sampleResult());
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

    /** 只替换 note，其它输入不变（用来验证"数据里的特殊字符会被转义"）。 */
    private static HtmlReport.Run withNote(String note) {
        HtmlReport.Run base = runWithOneRow(List.of());
        HtmlReport.Row row = new HtmlReport.Row(note, "GLOBAL", "内置模拟负载", sampleResult());
        return new HtmlReport.Run(base.command(), base.startedAt(), base.metaLines(), List.of(row),
                base.tables(), base.texts(), base.steps(), base.conclusion(), base.preconditions(),
                base.historyHeader(), base.historyRows(), base.tableHistory());
    }

    private static BenchResult sampleResult() {
        return new BenchResult(
                64, 256, 20000, 20000, 20000, 0, false,
                1000.0d, 50000.0d,
                101L, 909L, 7L, 77L, 5L, 55L, 555L,
                64, 17.8d, 256, true, "GLOBAL running=64");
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
