package com.zyd.game.windowbench;

import org.junit.Test;

import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static com.zyd.game.windowbench.Throws.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * 模块额度建议的回归。
 * <p>
 * 这是“按模块分配资源”的决策逻辑，算错了会让人把额度配歪（配小 → 模块排队；配大 → 挤掉别的模块），
 * 所以每条规则都要有对应断言：拐点怎么取、理论值怎么算、两者怎么合、什么时候提示“窗口不够”。
 */
public class ModuleAdvisorTest {

    /**
     * 拐点：吞吐到峰值 95% 的最小额度，而不是“最大额度”。
     * 这样“额度给到 64 就够了、再给不涨”能被识别出来，避免把额度一路配到窗口上限。
     */
    @Test
    public void kneeIsSmallestPermitReachingPlateau() {
        ModuleAdvisor.Report report = ModuleAdvisor.advise(512, 25, List.of(
                module("sworn_user", 1000, points(1, 200.0, 4, 900.0, 16, 1000.0, 64, 1000.0, 0, 1000.0))));

        ModuleAdvisor.Advice advice = report.advices().get(0);
        assertEquals("峰值 1000，95% = 950：16 是第一个达标的额度", 16, advice.kneePermit());
        assertTrue("额度确实在拦（拐点 < 窗口）: " + advice.rationale(), advice.limitIsBottleneck());
    }

    /**
     * 理论额度由 λ × S × (1+余量) 得出，并在与拐点比较时取较大者。
     * 这里 λ 很大，理论值超过拐点 → 建议必须以理论值为准（否则线上流量涨上来就会排队）。
     */
    @Test
    public void theoreticalDemandWinsWhenHigherThanKnee() {
        ModuleAdvisor.Report report = ModuleAdvisor.advise(2048, 25, List.of(
                // 服务时长 5ms（5000us），λ = 10000 条/秒 → 10000 × 0.005 × 1.25 = 63
                module("sworn_user", 10_000, points(8, 800.0, 16, 1000.0, 0, 1000.0))));

        ModuleAdvisor.Advice advice = report.advices().get(0);
        assertEquals("Little's Law：10000 × 5ms × 1.25", 63, advice.theoreticalPermit());
        assertEquals("理论值 63 > 拐点 16 → 建议 63", 63, advice.recommendedPermit());
        assertFalse("63 未触及单模块上限（= 窗口 2048）", advice.cappedByLimit());
    }

    /**
     * <b>窗口容量</b>的判据是"平均并发需求 Σ λᵢ × Sᵢ"，而不是"额度之和"。
     * <p>
     * 这两个量必须分开：额度是各模块的并发上限，上限之和大于窗口只说明"它们不能同时到各自的上限"，
     * 只要平均需求装得下就没问题。把两者混为一谈会导致两种相反的误判：
     * 为了"额度之和 ≤ 窗口"把额度配得过小，或看到"额度之和 ≤ 窗口"就以为窗口够用。
     */
    @Test
    public void concurrentDemandDecidesWindowCapacityNotPermitSum() {
        // 两个模块：λ=1000、S=5ms → 各需 5 个并发位置，合计 10；窗口 512 远远够用。
        ModuleAdvisor.Report report = ModuleAdvisor.advise(512, 0, List.of(
                module("a", 1000, points(16, 1000.0)),
                module("b", 1000, points(16, 1000.0))));

        assertEquals("并发需求 = ceil(1000 × 0.005)", 5, report.advices().get(0).concurrentDemand());
        assertEquals(10, report.totalConcurrentDemand());
        assertEquals("窗口余量 512 - 10", 502, report.windowHeadroom());
        assertTrue("需求远小于窗口时必须说明'够用 + 余量'而不是报削减: " + report.notes(),
                report.notes().stream().anyMatch(note -> note.contains("【窗口容量】")
                        && note.contains("≤ 窗口")));
        assertTrue("要给出'这个窗口最多能承受多少 λ': " + report.notes(),
                report.notes().stream().anyMatch(note -> note.contains("最多能承受")));
    }

    /**
     * 需求超过窗口 → 必须报"一定会互相挤占"，并给出需要的窗口与可持续 λ。
     */
    @Test
    public void demandAboveWindowIsReportedAsCertainContention() {
        // λ=100000、S=5ms → 单模块需求 500；两个模块合计 1000 > 窗口 512。
        ModuleAdvisor.Report report = ModuleAdvisor.advise(512, 0, List.of(
                module("a", 100_000, points(256, 1000.0)),
                module("b", 100_000, points(256, 1000.0))));

        assertTrue("需求合计应超过窗口: " + report.totalConcurrentDemand(),
                report.totalConcurrentDemand() > 512);
        assertTrue("余量为负", report.windowHeadroom() < 0);
        assertTrue("必须报出'一定会互相挤占': " + report.notes(),
                report.notes().stream().anyMatch(note -> note.contains("互相挤占")));
        assertTrue("要给出可持续 λ（应小于目标 λ 100000）: " + report.sustainableTotalQps(),
                report.sustainableTotalQps() < 200_000 && report.sustainableTotalQps() > 0);
    }

    /**
     * 余量不足 20% 时要提示"突发会立刻表现为排队" —— 需求是平均值，峰值会更高。
     */
    @Test
    public void thinHeadroomIsWarned() {
        // λ=19000、S=5ms → 需求 95；窗口 100 → 余量 5（5% < 20%）。
        ModuleAdvisor.Report report = ModuleAdvisor.advise(100, 0, List.of(
                module("a", 19_000, points(95, 1000.0))));

        assertEquals(95, report.totalConcurrentDemand());
        assertEquals(5, report.windowHeadroom());
        assertTrue("余量不足 20% 必须提示突发风险: " + report.notes(),
                report.notes().stream().anyMatch(note -> note.contains("余量不足 20%")));
    }

    /**
     * 可持续总速率：用"按 λ 加权的平均服务时长"除窗口。
     */
    @Test
    public void sustainableTotalQpsUsesWeightedServiceTime() {
        // a: λ=3000、S=2ms；b: λ=1000、S=10ms → 加权 S = (0.75×2 + 0.25×10) = 4ms
        // 窗口 400 → 400 / 0.004 = 100000
        ModuleAdvisor.Report report = ModuleAdvisor.advise(400, 0, List.of(
                moduleWithService("a", 3000, 16, 2000L),
                moduleWithService("b", 1000, 16, 10_000L)));

        assertEquals("加权平均服务时长 4ms", 100_000, report.sustainableTotalQps());
    }

    /**
     * 单模块额度上限（= 窗口本身）装不下该模块的平均并发需求 → 必须单独报。
     * <p>
     * 这是独立于窗口的第三个约束：窗口余量再大也没用，因为该模块自己拿不到足够的并发位置。
     * 不报的话，看的人会以为"额度已经给到上限了，那就是窗口的问题"，从而去调一个调不动的东西。
     */
    @Test
    public void demandAbovePerModuleLimitIsReported() {
        // 窗口 512 → 单模块上限 512；λ=200000、S=5ms → 需求 1000 > 512
        ModuleAdvisor.Report report = ModuleAdvisor.advise(512, 0, List.of(
                module("hot", 200_000, points(512, 1000.0))));

        assertEquals(512, report.perModuleLimit());
        assertEquals("需求 200000 × 0.005", 1000, report.advices().get(0).concurrentDemand());
        assertTrue("必须报出'给满额度也会排队': " + report.notes(),
                report.notes().stream().anyMatch(note -> note.contains("【单模块上限】")
                        && note.contains("给满额度它也会排队")));
        assertTrue("模块自己的提醒里也要有: " + report.advices().get(0).warnings(),
                report.advices().get(0).warnings().stream()
                        .anyMatch(warning -> warning.contains("超过单模块额度上限")));
    }

    /**
     * 建议额度过不了单模块上限（= 窗口本身）：必须被截断并标注，
     * 否则配上去会直接注册失败（框架不再静默收敛，而是抛异常）。
     */
    @Test
    public void recommendationIsCappedByPerModuleLimitAndReported() {
        ModuleAdvisor.Report report = ModuleAdvisor.advise(512, 25, List.of(
                module("sworn_user", 1_000_000, points(64, 1000.0, 0, 1000.0))));

        ModuleAdvisor.Advice advice = report.advices().get(0);
        assertEquals("单模块上限 = 窗口本身 = 512", 512, report.perModuleLimit());
        assertTrue("必须被截断: " + advice.recommendedPermit(), advice.cappedByLimit());
        assertEquals(512, advice.recommendedPermit());
        assertTrue("截断必须写进依据: " + advice.rationale(), advice.rationale().contains("截断"));
        assertTrue("全局提醒里要说清'想再涨就得同时提窗口': " + report.notes(),
                report.notes().stream().anyMatch(note -> note.contains("单模块上限")));
    }

    /**
     * 窗口装不下全部需求时：<b>先保“最低可用额度”（拐点），余量按需求比例分</b>，
     * 并且必须报出“谁被削到会排队”。
     * <p>
     * 这是“哪些模块可以少给”的答案：不是凭猜测排序，而是“低于拐点就掉容量，所以先保拐点”。
     */
    @Test
    public void allocationKeepsMinimumPermitAndReportsCuts() {
        // 三个模块：需求各 384（都被单模块上限 = 窗口本身截断），窗口只有 384。
        // 拐点分别是 16 / 64 / 200 → 保底合计 280 ≤ 384，余量 104 按 (need-knee) 比例分。
        ModuleAdvisor.Report report = ModuleAdvisor.advise(384, 0, List.of(
                module("cheap", 10_000_000, points(16, 1000.0)),
                module("mid", 10_000_000, points(64, 1000.0)),
                module("heavy", 10_000_000, points(200, 1000.0))));

        assertEquals("每个模块的需求都被单模块上限（= 窗口 384）截断", 384,
                report.advices().get(0).recommendedPermit());
        assertFalse("窗口装不下：需求合计 1152 > 384", report.allocationFitsWindow());

        ModuleAdvisor.Allocation heavy = report.allocationOf("heavy");
        assertEquals("保底必须给到拐点（低于它一定排队）", 200, heavy.minimum());
        assertTrue("heavy 至少拿到保底，不会排队: " + heavy, heavy.granted() >= heavy.minimum());
        assertEquals("heavy 的拐点 200，余量按需求比例分到 221", 221, heavy.granted());

        ModuleAdvisor.Allocation cheap = report.allocationOf("cheap");
        assertTrue("cheap 的拐点只有 16，它应该被削掉余量: " + cheap.granted(),
                cheap.cut() && !cheap.belowMinimum());
        assertEquals("保底 16 必须保留", true, cheap.granted() >= 16);
        assertEquals("cheap 只拿到保底 + 比例余量（16 + 45）", 61, cheap.granted());

        assertEquals("分配合计必须 ≤ 窗口", true, report.allocatedTotal() <= 384);
        assertTrue("必须报出被削的模块与幅度: " + report.notes(),
                report.notes().stream().anyMatch(note -> note.contains("cheap") && note.contains("余量")));
    }

    /**
     * 窗口连“都不排队”都做不到时：必须直说“会排队”，并且给出提高窗口所需的 windowFactor。
     * 这种时候不该用任何分配技巧掩盖“窗口不够”这个结论。
     * <p>
     * 构造：3 个模块的实测拐点都是 192（单模块上限 = 窗口本身 = 384，所以 192 不是被上限截出来的，
     * 而是实测的"低于它一定排队"下界）→ 保底合计 576 > 窗口 384。
     */
    @Test
    public void windowTooSmallForMinimumsIsReportedAsQueuing() {
        ModuleAdvisor.Report report = ModuleAdvisor.advise(384, 0, List.of(
                module("a", 1000, points(192, 1000.0)),
                module("b", 1000, points(192, 1000.0)),
                module("c", 1000, points(192, 1000.0))));

        assertTrue("必须报出'会排队': " + report.notes(),
                report.notes().stream().anyMatch(note -> note.contains("一定排队")));
        assertTrue("分配合计不应超过窗口: " + report.allocatedTotal(), report.allocatedTotal() <= 384);
        for (ModuleAdvisor.Allocation entry : report.allocation()) {
            assertTrue(entry.module() + " 应被标为低于最低可用额度（拿到 " + entry.granted()
                    + "，最低 " + entry.minimum() + "）", entry.belowMinimum());
        }
    }

    /**
     * 窗口装不下全部保底额度时，<b>按保障优先级依次满足</b>：
     * 优先保障（排队主导）先拿满，可压缩（CPU 饱和 / 服务时长主导）最后拿。
     * <p>
     * 这是"哪些模块可以接受少一点资源"的可执行答案 —— 依据是"额度对它的吞吐影响最小"，
     * 而不是"哪个模块更重要"（那是业务判断，工具不替人做）。
     */
    @Test
    public void priorityOrderDecidesWhoQueuesWhenFloorCannotBeMet() {
        // 三个模块的实测拐点都是 192，窗口只有 384 → 保底合计 576 装不下。
        // queue-first 是排队主导（优先保障）；svc-bound 是服务时长主导、cpu-bound 是 CPU 饱和（都可压缩）。
        ModuleAdvisor.Report report = ModuleAdvisor.advise(384, 0, List.of(
                moduleWithCpu("queue-first", 1000, 192, 40.0d, 5000L, 40L),
                moduleWithCpu("svc-bound", 1000, 192, 40.0d, 5000L, 6L),
                moduleWithCpu("cpu-bound", 1000, 192, 95.0d, 5000L, 6L)));

        assertEquals("排队主导 → 优先保障",
                "优先保障", report.allocationOf("queue-first").protection());
        assertEquals("CPU 饱和 → 可压缩",
                "可压缩", report.allocationOf("cpu-bound").protection());
        assertEquals("服务时长主导 → 可压缩",
                "可压缩", report.allocationOf("svc-bound").protection());

        assertEquals("优先保障的模块必须先拿满保底", 192,
                report.allocationOf("queue-first").granted());
        assertFalse("它不该被标成排队", report.allocationOf("queue-first").belowMinimum());
        assertTrue("可压缩的模块排在最后，会被削到排队（拿到 "
                        + report.allocationOf("cpu-bound").granted() + "）",
                report.allocationOf("cpu-bound").belowMinimum());
        assertTrue("同一优先级内按保底比例分（两个可压缩模块各拿一半）",
                report.allocationOf("svc-bound").granted() == report.allocationOf("cpu-bound").granted());
        assertEquals("分配合计刚好用完窗口", 384, report.allocatedTotal());
        assertTrue("必须报出谁被削到排队: " + report.notes(),
                report.notes().stream().anyMatch(note -> note.contains("queue-first") == false
                        && note.contains("一定排队")));
    }

    /**
     * 窗口够用时不该有削减，也不该出现“会排队”的提示。
     */
    @Test
    public void allocationWithoutCutsIsReportedAsFeasible() {
        ModuleAdvisor.Report report = ModuleAdvisor.advise(4096, 0, List.of(
                module("a", 1000, points(16, 1000.0)),
                module("b", 1000, points(32, 1000.0))));

        assertTrue("窗口 4096 装得下: " + report.notes(), report.allocationFitsWindow());
        assertEquals(48, report.allocatedTotal());
        assertTrue("要说明'无需削减': " + report.notes(),
                report.notes().stream().anyMatch(note -> note.contains("无需削减")));
    }

    /**
     * 保障优先级来自负载性质，不来自“谁更重要”（那是人的判断）：
     * 排队主导 = 优先保障（额度直接决定吞吐）；CPU 饱和 / 服务时长主导 = 可压缩。
     */
    @Test
    public void protectionFollowsLoadNature() {
        assertEquals("优先保障", ModuleAdvisor.protectionOf("排队主导（IO 阻塞型）"));
        assertEquals("可压缩", ModuleAdvisor.protectionOf("CPU 饱和（峰值 95.00%）"));
        assertEquals("可压缩", ModuleAdvisor.protectionOf("服务时长主导"));
        assertEquals("常规", ModuleAdvisor.protectionOf("未知"));
    }

    /**
     * 建议额度之和超过窗口 → 全局提醒（多模块互相挤占的硬前提）。
     * <p>
     * 单模块上限是<b>窗口本身</b>（不再是窗口/2），所以"总和超窗口"从 2 个模块起就可能出现 ——
     * 只要每个模块的需求都逼近整窗。这里用 3 个模块，各自的需求都被截到窗口上限。
     */
    @Test
    public void totalAboveWindowIsReported() {
        ModuleAdvisor.Report tight = ModuleAdvisor.advise(256, 0, List.of(
                module("a", 60_000, points(0, 1000.0)),
                module("b", 60_000, points(0, 1000.0)),
                module("c", 60_000, points(0, 1000.0))));

        assertEquals("每个模块都被单模块上限截断到 256", 768, tight.totalRecommendedPermit());
        assertTrue("和 768 超过窗口 256 时必须提示收缩或提窗口: " + tight.notes(),
                tight.notes().stream().anyMatch(note -> note.contains("超过窗口")));
    }

    /**
     * 建议额度之和远小于窗口 → 提示“窗口有余量、瓶颈不在窗口”，避免为了一个不存在的瓶颈提窗口。
     */
    @Test
    public void spareWindowIsReported() {
        ModuleAdvisor.Report loose = ModuleAdvisor.advise(1024, 0, List.of(
                module("tiny", 100, points(8, 1000.0))));

        assertTrue("建议额度远小于窗口时要提示余量: " + loose.notes(),
                loose.notes().stream().anyMatch(note -> note.contains("余量")));
    }

    /**
     * 负载性质：CPU 打满的模块不该被“加额度”，而 IO 排队主导的模块加额度有效。
     * 这条决定了“哪个模块需要更多资源”的答案，所以两种都要能判出来。
     */
    @Test
    public void loadNatureDistinguishesCpuSaturatedFromQueueBound() {
        ModuleAdvisor.Advice cpu = ModuleAdvisor.advise(512, 0, List.of(
                module("cpu_mod", 1000, pointsWithCpu(64, 1000.0, 95.0d, 10L, 10L)))).advices().get(0);
        assertTrue("CPU 峰值 95% → CPU 饱和: " + cpu.loadNature(), cpu.loadNature().contains("CPU 饱和"));

        // 服务时长 5ms（5000us）、端到端 P50 20ms → 排队占比 75% → 排队主导
        ModuleAdvisor.Advice io = ModuleAdvisor.advise(512, 0, List.of(
                module("io_mod", 1000, points(64, 1000.0)))).advices().get(0);
        assertTrue("端到端远大于服务时长 → 排队主导: " + io.loadNature(), io.loadNature().contains("排队主导"));

        ModuleAdvisor.Advice plain = ModuleAdvisor.advise(512, 0, List.of(
                module("plain_mod", 1000, pointsWithE2e(64, 1000.0, 5000L, 6L)))).advices().get(0);
        assertTrue("端到端 ≈ 服务时长 → 服务时长主导: " + plain.loadNature(),
                plain.loadNature().contains("服务时长主导"));
    }

    /**
     * 拿不到服务时长（真实业务负载）时：用“不限制档位的端到端 P50"近似，并且必须提醒它偏大。
     * 提醒是刚需 —— 不提醒的话，看的人会以为这个额度是精确值。
     */
    @Test
    public void missingServiceTimingFallsBackToE2eAndWarns() {
        ModuleAdvisor.Report report = ModuleAdvisor.advise(512, 0, List.of(
                new ModuleAdvisor.ModuleInput("real_mod", 1000, List.of(
                        new ModuleAdvisor.Point(64, resultNoServiceTiming(64, 1000.0, 20L))))));

        ModuleAdvisor.Advice advice = report.advices().get(0);
        assertEquals("1000 条/秒 × 20ms × 1.0", 20, advice.theoreticalPermit());
        assertTrue("必须提醒 S 是近似值: " + advice.warnings(),
                advice.warnings().stream().anyMatch(w -> w.contains("端到端 P50")));
    }

    /**
     * XML 片段要能直接粘贴：包含 <Module> 行、每个模块一条、额度是<b>分配后</b>的值。
     * <p>
     * 用分配后的值而不是需求量：贴上去就该能生效，不该让看的人再自己算一遍。
     */
    @Test
    public void xmlSnippetIsPasteReady() {
        ModuleAdvisor.Report report = ModuleAdvisor.advise(512, 25, List.of(
                module("sworn_user", 1000, points(16, 1000.0, 64, 1000.0)),
                module("sworn_team", 1000, points(8, 1000.0, 64, 1000.0))));

        String snippet = report.xmlSnippet();
        assertTrue(snippet.contains("<Module name=\"sworn_user\" maxConcurrentTasks=\"16\"/>"));
        assertTrue(snippet.contains("<Module name=\"sworn_team\" maxConcurrentTasks=\"8\"/>"));
        assertTrue("片段要带上前提（目标总速率与窗口关系），否则贴进去就丢了上下文",
                snippet.contains("目标总速率") && snippet.contains("窗口"));
        assertFalse("窗口装得下时不该出现削减警告", snippet.contains("装不下"));
    }

    /**
     * 窗口装不下时，片段里写的必须是削减后的值，并且明确标注这是被削过的。
     * <p>
     * 构造：3 个模块需求各 384（被单模块上限 = 窗口本身截断），窗口 384 → 需求合计 1152 > 384。
     * 保底（拐点）分别是 192 / 16 / 16，所以后两个只被削掉余量、不会排队。
     */
    @Test
    public void xmlSnippetUsesCutValuesAndSaysSo() {
        ModuleAdvisor.Report report = ModuleAdvisor.advise(384, 0, List.of(
                module("heavy", 10_000_000, points(192, 1000.0)),
                module("mid", 10_000_000, points(16, 1000.0)),
                module("light", 10_000_000, points(16, 1000.0))));

        assertFalse("需求合计 1152 > 窗口 384: " + report.totalRecommendedPermit(),
                report.allocationFitsWindow());
        String snippet = report.xmlSnippet();
        assertTrue("装不下时必须声明: " + snippet, snippet.contains("装不下"));
        ModuleAdvisor.Allocation light = report.allocationOf("light");
        assertTrue("light 会被削: " + light, light.cut());
        assertFalse("但不会削到排队（拐点只有 16）: " + light, light.belowMinimum());
        assertTrue("片段里要写明被削的幅度: " + snippet, snippet.contains("被削到"));
        assertEquals("heavy 拿到保底 192 + 比例余量 33", 225,
                report.allocationOf("heavy").granted());
    }

    /**
     * 没有实测点时不能编建议：直接抛错比“给出一个基于空数据的数字”安全。
     */
    @Test
    public void emptySweepFailsFast() {
        assertThrows(IllegalArgumentException.class, () -> ModuleAdvisor.advise(
                512, 0, List.of(new ModuleAdvisor.ModuleInput("empty", 100, List.of()))));
    }

    // ------------------------------------------------------------------
    // 构造实测点
    // ------------------------------------------------------------------

    private static ModuleAdvisor.ModuleInput module(String name, int targetQps, List<ModuleAdvisor.Point> points) {
        return new ModuleAdvisor.ModuleInput(name, targetQps, points);
    }

    /**
     * 额度-吞吐对：{@code 1,200.0, 4,900.0, ...}（额度, 吞吐 msg/s）。
     * 服务时长固定 5ms、端到端 P50 20ms 且 CPU 40%，用来把“排队主导”造出来。
     */
    private static List<ModuleAdvisor.Point> points(Object... pairs) {
        List<ModuleAdvisor.Point> points = new java.util.ArrayList<>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            int permit = ((Number) pairs[i]).intValue();
            double throughput = ((Number) pairs[i + 1]).doubleValue();
            points.add(new ModuleAdvisor.Point(permit, result(permit, throughput, 40.0d, 5000L, 20L)));
        }
        return points;
    }

    private static List<ModuleAdvisor.Point> pointsWithCpu(int permit, double throughput, double cpu,
                                                           long serviceUs, long e2eMs) {
        return List.of(new ModuleAdvisor.Point(permit, result(permit, throughput, cpu, serviceUs, e2eMs)));
    }

    /**
     * 指定拐点与 CPU 的模块：用来构造"排队主导"（低 CPU + 端到端远大于服务时长）
     * 与"CPU 饱和"（CPU ≥ 90%）两类，验证保障优先级。
     */
    private static ModuleAdvisor.ModuleInput moduleWithCpu(String name, int targetQps, int kneePermit,
                                                           double cpu, long serviceUs, long e2eMs) {
        return new ModuleAdvisor.ModuleInput(name, targetQps,
                List.of(new ModuleAdvisor.Point(kneePermit, result(kneePermit, 1000.0, cpu, serviceUs, e2eMs))));
    }

    /**
     * 指定服务时长的模块：用来验证"并发需求 = λ × S"与加权平均服务时长。
     * 端到端取与服务时长同量级，避免被判成"排队主导"而影响其他断言。
     */
    private static ModuleAdvisor.ModuleInput moduleWithService(String name, int targetQps, int kneePermit,
                                                               long serviceUs) {
        long e2eMs = Math.max(1L, serviceUs / 1000L);
        return new ModuleAdvisor.ModuleInput(name, targetQps,
                List.of(new ModuleAdvisor.Point(kneePermit,
                        result(kneePermit, 1000.0, 40.0d, serviceUs, e2eMs))));
    }

    private static List<ModuleAdvisor.Point> pointsWithE2e(int permit, double throughput,
                                                           long serviceUs, long e2eMs) {
        return List.of(new ModuleAdvisor.Point(permit, result(permit, throughput, 40.0d, serviceUs, e2eMs)));
    }

    private static BenchResult result(int window, double throughput, double cpu, long serviceP50Us, long e2eP50Ms) {
        return new BenchResult(window, 256, 20_000, 20_000, 20_000, 0, false,
                1000.0d, throughput, serviceP50Us, serviceP50Us * 2,
                e2eP50Ms / 2, e2eP50Ms, e2eP50Ms, e2eP50Ms * 2, e2eP50Ms * 3,
                64, cpu, 256, true, "GLOBAL running=64");
    }

    /**
     * 真实业务负载：{@code serviceTiming=false}（拿不到框架服务时长）。
     */
    private static BenchResult resultNoServiceTiming(int window, double throughput, long e2eP50Ms) {
        return new BenchResult(window, 256, 20_000, 20_000, 20_000, 0, false,
                1000.0d, throughput, 0L, 0L, 0L, 0L, e2eP50Ms, e2eP50Ms * 2, e2eP50Ms * 3,
                64, 40.0d, 256, false, "SWORN running=64");
    }

    static {
        // 断言消息里带上数字更容易定位，用 Locale.ROOT 保证跨机器一致。
        Locale.setDefault(Locale.ROOT);
    }
}
