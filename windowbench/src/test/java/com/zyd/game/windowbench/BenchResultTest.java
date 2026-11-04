package com.zyd.game.windowbench;

import org.junit.Test;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static com.zyd.game.windowbench.Throws.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * 结果行编解码契约的回归。
 * <p>
 * 这一组用例守的是"父进程不要把缺失字段当成 0"：{@code BenchResult.decode} 过去用
 * {@code fields.getOrDefault(key, "0")}，子进程输出少一个字段时不会报错，而是把 0 写进表格、
 * {@code history.tsv} 与结论。最危险的组合是
 * {@code rejected} 缺失 → 0 → 场景里的 {@code <expect metric="rejected" equals="0"/>}
 * <b>静默通过</b>：一份"看起来完美的错结论"就进了留底。
 * <p>
 * 父子两端是同一次构建的两半，字段对不上只可能是契约破了，必须当场炸掉并说清缺的是哪个字段。
 */
public class BenchResultTest {

    /**
     * 样本刻意让每个字段都取非默认值 —— 只有这样"字段接错位"（例如把 queue 的解析接到 e2e 上）
     * 才会被 round-trip 用例发现；全 0 的样本对这类错误完全免疫。
     */
    private static BenchResult sample() {
        return new BenchResult(
                512, 2000, 100000, 99999, 99998, 1, true,
                1234.5d, 81000.0d,
                101L, 909L, 7L, 77L, 5L, 55L, 555L,
                60, 87.5d, 2000, true,
                "GLOBAL mailboxes=2000 running=12 rejected=1");
    }

    @Test
    public void roundTripKeepsEveryField() {
        BenchResult original = sample();
        BenchResult decoded = BenchResult.decode(original.encode());
        // record 的 equals 逐字段比较，所以"解析接到错字段"会被这里抓到。
        assertEquals(original, decoded);
        // 快照里有空格，必须完整还原（它是报告里"runtime 快照"那一行）
        assertEquals(original.statsSummary(), decoded.statsSummary());
    }

    /**
     * 每个必需字段缺失都必须报错，并点出字段名。
     * <p>
     * 这是本类里最重要的一条：逐一摘掉每个字段，逐个验证"报错 + 报的是它"。
     */
    @Test
    public void missingFieldMustBeRejectedNotDefaultedToZero() {
        String line = sample().encode();
        for (String field : BenchResult.requiredFields()) {
            String broken = removeField(line, field);
            IllegalStateException e = assertThrows("字段 " + field + " 缺失时必须报错，不能填 0",
                    IllegalStateException.class, () -> BenchResult.decode(broken));
            assertTrue("错误信息要点出缺的是哪个字段（" + field + "）: " + e.getMessage(),
                    e.getMessage().contains(field));
        }
    }

    /**
     * 显式记一条：{@code rejected} 缺失绝不能被当成 0 —— 否则场景断言
     * {@code <expect metric="rejected" equals="0"/>} 会静默通过。
     */
    @Test
    public void missingRejectedMustNotSilentlyPassTheZeroAssertion() {
        String broken = removeField(sample().encode(), "rejected");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> BenchResult.decode(broken));
        assertTrue(e.getMessage(), e.getMessage().contains("rejected"));
    }

    @Test
    public void nonNumericValueMustBeRejected() {
        String broken = sample().encode().replace("queueP99ms=77", "queueP99ms=abc");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> BenchResult.decode(broken));
        assertTrue("错误信息要带字段名: " + e.getMessage(), e.getMessage().contains("queueP99ms"));
    }

    /**
     * 布尔字段只接受 true/false：{@code Boolean.parseBoolean} 会把任何其它值静默当成 false，
     * 那等于把"契约破了"伪装成"这个标志是 false"。
     */
    @Test
    public void nonBooleanFlagMustBeRejected() {
        String broken = sample().encode().replace("serviceTiming=true", "serviceTiming=yes");
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> BenchResult.decode(broken));
        assertTrue("错误信息要带字段名: " + e.getMessage(), e.getMessage().contains("serviceTiming"));
    }

    @Test
    public void missingStatsSegmentMustBeRejected() {
        String line = sample().encode();
        String broken = line.substring(0, line.indexOf("stats=\""));
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> BenchResult.decode(broken));
        assertTrue("错误信息要提到 stats: " + e.getMessage(), e.getMessage().contains("stats"));
    }

    @Test
    public void nonResultLineIsIgnored() {
        assertNull(BenchResult.decode("普通日志行"));
        assertNull(BenchResult.decode(null));
        assertNull(BenchResult.decode("WINDOWBENCH_RESULTX window=1"));
    }

    /**
     * {@code moduleGate} 靠这一段判"额度够不够"，所以它必须能从<b>解码后</b>的结果里摘出来。
     * <p>
     * 为什么用 round-trip 而不是直接构造：{@code moduleGate} 拿到的是<b>子进程回传、父进程解码</b>
     * 之后的对象，而 {@code stats} 是唯一一段"引号包住的自由文本"。只断言构造出的对象，
     * 会漏掉"标记在编解码里被吃掉/被截断"这类只在真实路径上出现的问题。
     */
    @Test
    public void targetModulePermitSummarySurvivesRoundTrip() {
        String moduleSegment = "module=sworn_team, profile=SWORN, permit=16, source=override(<Module>),"
                + " inFlight=13, peak=13, usage=81%, denied=0";
        BenchResult original = withStats("GLOBAL mailboxes=2000 running=12"
                + " " + BenchResult.TARGET_MODULE_MARKER + moduleSegment);
        assertEquals(moduleSegment, original.targetModulePermitSummary());
        assertEquals("被测模块那段必须原样穿过编解码",
                moduleSegment, BenchResult.decode(original.encode()).targetModulePermitSummary());
    }

    /**
     * 没有该段时返回空串，而不是 null、也不是异常。
     * <p>
     * 两种真实来源：内置模拟负载（被测模块就是驱动模块，没有业务模块额度可报）与
     * 观测面关闭（{@code -Dcom.zyd.game.actor.observe} 未开，子进程拿不到快照）。
     * {@code moduleGate} 用 {@code isEmpty()} 判断是否多打一行，返回 null 会在那里变成 NPE。
     */
    @Test
    public void targetModulePermitSummaryIsEmptyWhenAbsent() {
        assertEquals("", sample().targetModulePermitSummary());
        assertEquals("", withStats(null).targetModulePermitSummary());
    }

    /**
     * 运行太短必须被判成"只测到预热"，否则短跑的平台期会被当成硬件上限。
     * <p>
     * 实测依据（2026-09-21）：同一配置（`sworn_team`、窗口 512、额度不绑）只改消息数 ——
     * 20 万条（约 0.55 秒）→ 361,284 msg/s；4000 万条（约 23 秒）→ 1,740,840 msg/s，**差 4.8 倍**。
     * 短跑的曲线平滑稳定、完全不像错误，所以必须由代码喊出来。
     */
    @Test
    public void shortRunIsFlaggedAsWarmupNotSteadyState() {
        assertTrue("0.5 秒的运行必须被判成预热（实测 200k 条就是 0.55 秒）",
                withWallMs(550.0d).warmupDominated());
        assertTrue("刚好低于阈值也要报警",
                withWallMs(BenchResult.MIN_STEADY_STATE_MILLIS - 1.0d).warmupDominated());
        assertTrue("到阈值就不再报警（避免狼来了）",
                !withWallMs(BenchResult.MIN_STEADY_STATE_MILLIS).warmupDominated());
        assertTrue("23 秒的稳态运行不该报警", !withWallMs(23_000.0d).warmupDominated());
        assertTrue("一条都没完成时不报警（没有吞吐可谈）",
                !withCompleted(0, 550.0d).warmupDominated());
    }

    /**
     * 构造一个只改 {@code wallMs} 的样本。
     */
    private static BenchResult withWallMs(double wallMs) {
        return withCompleted(sample().completed(), wallMs);
    }

    /**
     * 构造一个改 {@code completed} 与 {@code wallMs} 的样本。
     */
    private static BenchResult withCompleted(int completed, double wallMs) {
        BenchResult base = sample();
        return new BenchResult(
                base.window(), base.actors(), base.messages(), base.accepted(), completed,
                base.rejected(), base.incomplete(), wallMs, base.throughputPerSec(),
                base.serviceP50Us(), base.serviceP99Us(), base.queueP50Ms(), base.queueP99Ms(),
                base.e2eP50Ms(), base.e2eP99Ms(), base.e2eMaxMs(), base.peakRunning(),
                base.processCpuMaxPercent(), base.mailboxCount(), base.serviceTimingAvailable(),
                base.statsSummary());
    }

    /**
     * 构造一个只改 {@code stats} 的样本（其余字段取 {@link #sample()} 的值）。
     */
    private static BenchResult withStats(String statsSummary) {
        BenchResult base = sample();
        return new BenchResult(
                base.window(), base.actors(), base.messages(), base.accepted(), base.completed(),
                base.rejected(), base.incomplete(), base.wallMs(), base.throughputPerSec(),
                base.serviceP50Us(), base.serviceP99Us(), base.queueP50Ms(), base.queueP99Ms(),
                base.e2eP50Ms(), base.e2eP99Ms(), base.e2eMaxMs(), base.peakRunning(),
                base.processCpuMaxPercent(), base.mailboxCount(), base.serviceTimingAvailable(),
                statsSummary);
    }

    /**
     * 契约对齐：{@code encode()} 写出的每个标量字段都必须在必需字段清单里。
     * <p>
     * 这条防的是"以后给 encode 加了字段、忘了在 decode 侧校验"——那种漏网字段又会退回
     * "缺失即 0"的老问题。stats 段是引号包起来的独立结构，不算标量字段。
     */
    @Test
    public void everyEncodedScalarFieldIsDeclaredRequired() {
        String line = sample().encode();
        String body = line.substring(BenchResult.RESULT_PREFIX.length());
        body = body.substring(0, body.indexOf("stats=\""));
        Set<String> emitted = new LinkedHashSet<>();
        for (String token : body.trim().split("\\s+")) {
            int eq = token.indexOf('=');
            if (eq > 0) {
                emitted.add(token.substring(0, eq));
            }
        }
        assertEquals("encode 写出的字段与 requiredFields 必须完全一致",
                emitted, new HashSet<>(BenchResult.requiredFields()));
    }

    /**
     * 从结果行里摘掉某个 {@code key=value} 字段，并确认真的摘掉了（否则用例本身会假通过）。
     * <p>
     * 值里不能吞引号（{@code [^\s"]+} 而不是 {@code [^\s]+}）：快照段 {@code stats="…"} 里可能
     * 出现同名字段（例如 {@code running=12}），用 {@code [^\s]+} 会把收尾引号一起吃掉，
     * 于是"摘掉字段"变成了"把结果行弄坏"，用例测的就不再是它想测的东西。
     */
    private static String removeField(String line, String field) {
        String broken = line.replaceAll("(^|\\s)" + field + "=[^\\s\"]+", "$1");
        assertTrue("样本行里本该有 " + field + " 字段，摘除失败: " + line, !broken.equals(line));
        return broken;
    }
}
