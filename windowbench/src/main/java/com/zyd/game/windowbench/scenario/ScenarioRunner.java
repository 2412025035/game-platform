package com.zyd.game.windowbench.scenario;

import com.zyd.game.windowbench.BenchExecutor;
import com.zyd.game.windowbench.BenchPlan;
import com.zyd.game.windowbench.BenchResult;
import com.zyd.game.windowbench.Options;
import com.zyd.game.windowbench.PlanFactory;
import com.zyd.game.windowbench.Report;
import com.zyd.game.windowbench.RunRecorder;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 场景执行器：把 {@link Scenario} 的步骤按顺序跑完，并汇总成一份可复盘的报告。
 * <p>
 * 与单次命令的区别（也是它存在的理由）：
 * <ul>
 *   <li><b>按顺序</b>执行多步，支持阶段标记、停顿、断言；</li>
 *   <li>所有步骤的结果汇总进<b>同一个</b>留底目录（{@code meta / report / steps.tsv /
 *       assertions.txt / conclusion.txt}），一次评估一份归档，而不是散成十几个目录；</li>
 *   <li>断言失败<b>不会立刻中断</b>（除非配置 {@code onFail=abort}）：
 *       一次跑完才能看到"是只有某一步劣化，还是全程都劣化"；</li>
 *   <li>退出码反映成败：有断言失败时非 0，便于接进流水线做门禁。</li>
 * </ul>
 */
public final class ScenarioRunner {

    private final Scenario scenario;
    private final RunRecorder recorder;
    private final List<String> assertionFailures = new ArrayList<>();

    /**
     * 上一步 {@code run} 产生的全部结果行（供 {@code expect} 求值）。
     */
    private List<BenchResult> lastRunResults = List.of();
    /**
     * 上一步 {@code run} 的标签（用于断言失败信息里定位）。
     */
    private String lastRunLabel = "(无)";
    private boolean abortOnFailure;

    private ScenarioRunner(Scenario scenario, RunRecorder recorder) {
        this.scenario = scenario;
        this.recorder = recorder;
    }

    /**
     * 执行场景。
     *
     * @param scenario    场景
     * @param resultsRoot 留底根目录
     * @return 有断言失败时返回 false
     */
    public static boolean execute(Scenario scenario, Path resultsRoot) {
        try (RunRecorder recorder = RunRecorder.start("scenario-" + safeName(scenario.name()),
                resultsRoot, describeArgs(scenario), metaBanner(scenario))) {
            Report.line("场景          : " + scenario.name());
            Report.line("场景文件      : " + (scenario.source() == null ? "(代码内联)" : scenario.source()));
            Report.line("结果留底      : " + recorder.directory().toAbsolutePath());
            Report.line("步骤数        : " + scenario.steps().size());
            Report.blank();
            ScenarioRunner runner = new ScenarioRunner(scenario, recorder);
            boolean ok = runner.runAll();
            runner.writeConclusion();
            // 结论行要在留底关闭之前打（此时 stdout 还是 tee，所以它会进 report.txt）：
            // 调用方（ScenarioMain / RunScenario）随后只会设退出码，那时 stdout 已还原 ——
            // 在那里打的话，report.txt 里恰好缺"这一轮过没过"这一行。
            Report.blank();
            if (ok) {
                Report.line("场景执行完成：断言全部通过（退出码 0）。");
            } else {
                Report.line("场景断言未全部通过（退出码 2）：明细见 conclusion.txt / steps.tsv，"
                        + "摘要与逐档位结果见 report.html");
            }
            return ok;
        } catch (IOException e) {
            throw new IllegalStateException("初始化结果留底失败: " + resultsRoot, e);
        }
    }

    /**
     * 按顺序执行全部步骤。
     */
    private boolean runAll() {
        abortOnFailure = "abort".equalsIgnoreCase(scenario.defaults().getOrDefault("onFail", "continue"));
        int runIndex = 0;
        for (Scenario.Step step : scenario.steps()) {
            if (step instanceof Scenario.Run run) {
                runIndex++;
                executeRun(run, runIndex);
            } else if (step instanceof Scenario.Pause pause) {
                executePause(pause);
            } else if (step instanceof Scenario.Expect expect) {
                executeExpect(expect);
                if (abortOnFailure && !assertionFailures.isEmpty()) {
                    Report.line(">>> onFail=abort：断言失败，提前结束场景");
                    break;
                }
            } else if (step instanceof Scenario.Phase phase) {
                Report.blank();
                Report.line("================ 阶段: " + phase.name() + " ================");
                recorder.recordStep("phase", phase.name(), "", Map.of());
            } else if (step instanceof Scenario.Echo echo) {
                Report.line("(记) " + echo.text());
            }
        }
        return assertionFailures.isEmpty();
    }

    /**
     * 执行一次 run：把全局默认与步骤选项合并，按命令展开成若干次"跑一个窗口"。
     */
    private void executeRun(Scenario.Run run, int runIndex) {
        Map<String, String> options = Options.merge(scenario.defaults(), run.options());
        // name/onFail 是场景层的关键字，不能混进基准参数。
        options.remove("name");
        options.remove("onFail");
        String label = "run" + runIndex + "-" + run.command();

        Report.blank();
        Report.line("---------- [" + label + "] " + run.command() + " "
                + Options.describe(run.options()) + " ----------");
        recorder.recordStep("run-start", label, run.command(), run.options());

        List<BenchResult> results = switch (run.command()) {
            case "sweep" -> runSweep(options);
            case "single" -> List.of(BenchExecutor.run(PlanFactory.from(options, Options.intOf(options, "window", 256))));
            case "modulegate" -> runModuleGate(options);
            case "calibrate" -> runCalibrate(options);
            default -> throw new IllegalArgumentException(
                    "场景里不支持的命令: " + run.command()
                            + "（可用 sweep / single / moduleGate / calibrate；"
                            + "discover 与 template 只属于单次命令模式，不能出现在场景里）");
        };
        lastRunResults = results;
        lastRunLabel = label;
        for (BenchResult result : results) {
            recorder.record(result, label,
                    PlanFactory.profileName(options), PlanFactory.adapterName(options));
        }
        Report.line("[" + label + "] 完成，共 " + results.size() + " 行结果");
    }

    /**
     * 按窗口列表逐个跑（与命令行 sweep 同一口径）。
     */
    private List<BenchResult> runSweep(Map<String, String> options) {
        int[] windows = Options.intList(options, "windows", BenchPlan.DEFAULT_WINDOWS);
        Report.line(BenchResult.header());
        List<BenchResult> results = new ArrayList<>(windows.length);
        for (int window : windows) {
            BenchResult result = BenchExecutor.run(PlanFactory.from(options, window));
            results.add(result);
            Report.line(result.row());
        }
        BenchResult.SweepConclusion conclusion = BenchResult.conclude(results, Options.intOf(options, "plateau", 95));
        Report.line("结论: 峰值 " + String.format(Locale.ROOT, "%.0f", conclusion.peak() == null
                ? 0.0d : conclusion.peak().throughputPerSec()) + " msg/s"
                + "，平台期=" + conclusion.plateauReached()
                + (conclusion.recommended() == null ? "" : "，推荐窗口=" + conclusion.recommended().window()));
        return results;
    }

    /**
     * 固定窗口，只扫模块额度（与命令行 moduleGate 同一口径）。
     */
    private List<BenchResult> runModuleGate(Map<String, String> options) {
        int window = Options.intOf(options, "window", 512);
        int[] permits = Options.intList(options, "permits", new int[]{1, 2, 4, 8, 16, 32, 64, 0});
        Report.line(BenchResult.header());
        List<BenchResult> results = new ArrayList<>(permits.length);
        for (int permit : permits) {
            BenchPlan plan = PlanFactory.from(options, window).withModulePermit(permit);
            BenchResult result = BenchExecutor.run(plan);
            results.add(result);
            Report.line(result.row() + "   <- modulePermit=" + (permit <= 0 ? "无" : permit));
        }
        return results;
    }

    /**
     * 标定：先测服务时长，再按目标吞吐反推窗口。
     * <p>
     * 注意：真实业务负载没有服务时长，此时必须由场景显式给 {@code serviceMs}，
     * 否则会报错而不是"默默用端到端延迟"（那会把窗口配大）。
     */
    private List<BenchResult> runCalibrate(Map<String, String> options) {
        int targetQps = Options.intOf(options, "targetQps", 20_000);
        int safety = Options.intOf(options, "safety", 20);
        Double serviceMs = Options.doubleOrNull(options, "serviceMs");
        List<BenchResult> results = new ArrayList<>();
        if (serviceMs == null) {
            int probeWindow = Options.intOf(options, "window", 512);
            BenchResult measured = BenchExecutor.run(PlanFactory.from(options, probeWindow));
            results.add(measured);
            if (!measured.serviceTimingAvailable()) {
                throw new IllegalStateException(
                        "真实业务负载拿不到服务时长，请在场景里给 serviceMs（用业务侧埋点数据），"
                                + "不要用端到端延迟反推窗口。");
            }
            serviceMs = measured.serviceMedianMs();
            Report.line("测得服务时长 P50 = " + String.format(Locale.ROOT, "%.2f", serviceMs) + " ms");
        }
        int recommended = BenchResult.calibrateWindow(targetQps, serviceMs, safety);
        int cores = Runtime.getRuntime().availableProcessors();
        Report.line("标定: 目标 " + targetQps + " msg/s，服务时长 "
                + String.format(Locale.ROOT, "%.2f", serviceMs) + " ms，推荐窗口 = " + recommended
                + "（windowFactor = " + BenchResult.windowFactorFor(recommended, cores) + "）");
        return results;
    }

    /**
     * 停顿：等下游/GC 稳定，避免上一步的余波污染下一步。
     */
    private void executePause(Scenario.Pause pause) {
        if (pause.seconds() <= 0) {
            return;
        }
        Report.line("(停顿 " + pause.seconds() + " 秒，让下游与 GC 稳定)");
        recorder.recordStep("pause", pause.seconds() + "s", "", Map.of());
        try {
            Thread.sleep(pause.seconds() * 1_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("场景在停顿期间被中断", e);
        }
    }

    /**
     * 断言：对最近一次 run 的<b>每一行</b>求值，逐行报告不满足的原因。
     */
    private void executeExpect(Scenario.Expect expect) {
        if (lastRunResults.isEmpty()) {
            recordFailure(expect, "最近一次 run 没有产生任何结果行（检查上一步是否失败）");
            return;
        }
        int failed = 0;
        for (BenchResult result : lastRunResults) {
            Double actual = metricOf(result, expect.metric());
            if (actual == null) {
                recordFailure(expect, "不认识的指标: " + expect.metric());
                return;
            }
            if (!expect.test(actual)) {
                failed++;
                String message = "[" + lastRunLabel + "] window=" + result.window()
                        + " " + expect.metric() + "=" + trim(actual) + " 不满足 " + expect.describe();
                recordFailure(expect, message);
            }
        }
        if (failed == 0) {
            String ok = "通过: " + expect.describe() + "（检查了 " + lastRunResults.size() + " 行）";
            Report.line("(断言) " + ok);
            recorder.recordStep("assert-pass", expect.describe(), "", Map.of());
        }
    }

    /**
     * 把指标名映射到一行结果里的数值。
     * <p>
     * 用显式映射而不是反射：指标名是"给人看的契约"，改名时应该逼着这里一起改（编译期就能发现），
     * 而不是靠反射在运行时静默返回 null。
     *
     * @return null 表示指标名不认识
     */
    private static Double metricOf(BenchResult result, String metric) {
        return switch (metric) {
            case "throughput" -> result.throughputPerSec();
            case "e2eP99ms" -> (double) result.e2eP99Ms();
            case "e2eP50ms" -> (double) result.e2eP50Ms();
            case "e2eMaxMs" -> (double) result.e2eMaxMs();
            case "svcP99us" -> (double) result.serviceP99Us();
            case "svcP50us" -> (double) result.serviceP50Us();
            case "queueP99ms" -> (double) result.queueP99Ms();
            case "queueP50ms" -> (double) result.queueP50Ms();
            case "rejected" -> (double) result.rejected();
            case "completed" -> (double) result.completed();
            case "peakRunning" -> (double) result.peakRunning();
            case "cpuPercent" -> result.processCpuMaxPercent();
            case "mailboxes" -> (double) result.mailboxCount();
            case "window" -> (double) result.window();
            default -> null;
        };
    }

    private void recordFailure(Scenario.Expect expect, String message) {
        assertionFailures.add(message);
        Report.line("(断言) 失败: " + message);
        recorder.recordStep("assert-fail", expect.describe(), message, Map.of());
    }

    /**
     * 写汇总结论：结论 + 断言结果 + 适用前提。
     */
    private void writeConclusion() {
        StringBuilder sb = new StringBuilder();
        sb.append("场景      : ").append(scenario.name()).append(System.lineSeparator());
        sb.append("步骤      : ").append(outcomesSummary()).append(System.lineSeparator());
        sb.append("断言      : ")
                .append(assertionFailures.isEmpty() ? "全部通过" : assertionFailures.size() + " 条失败")
                .append(System.lineSeparator());
        if (!assertionFailures.isEmpty()) {
            sb.append(System.lineSeparator()).append("失败明细：").append(System.lineSeparator());
            for (String failure : assertionFailures) {
                sb.append("- ").append(failure).append(System.lineSeparator());
            }
        }
        recorder.writeConclusion(sb.toString(), preconditions());
    }

    private String outcomesSummary() {
        long runs = scenario.steps().stream().filter(Scenario.Run.class::isInstance).count();
        long pauses = scenario.steps().stream().filter(Scenario.Pause.class::isInstance).count();
        long expects = scenario.steps().stream().filter(Scenario.Expect.class::isInstance).count();
        return "run=" + runs + " pause=" + pauses + " expect=" + expects;
    }

    /**
     * 本次评估的适用前提 —— 与结论一起留底，避免数字被脱离上下文引用。
     */
    private List<String> preconditions() {
        List<String> lines = new ArrayList<>();
        lines.add("窗口口径：Little's Law，窗口 ≈ 目标吞吐 × 单条消息服务时长；不是按核数推导。");
        lines.add("本机核数 = " + Runtime.getRuntime().availableProcessors()
                + "；真正并行度还受 carrier 池限制（jdk.virtualThreadScheduler.parallelism 默认 = 核数）。");
        lines.add("每一步都 fork 独立 JVM（配置是进程级单例），测试配置给被测模块接近整窗的额度"
                + "（生产上同一窗口若还有别的模块，必须按 Σ(permit) ≤ 窗口 分摊）。");
        boolean usesAdapter = scenario.defaults().containsKey("adapterClass")
                || scenario.defaults().containsKey("adapterSource")
                || scenario.steps().stream().filter(Scenario.Run.class::isInstance)
                .map(Scenario.Run.class::cast)
                .anyMatch(run -> run.options().containsKey("adapterClass")
                        || run.options().containsKey("adapterSource"));
        lines.add(usesAdapter
                ? "本次使用真实业务负载：写操作会真实落库（累加型），请确认压测账号与库；"
                + "真实负载拿不到服务时长，标定窗口需显式给 serviceMs。"
                : "本次使用内置模拟负载：数值反映框架与调度能力，不含真实下游（DB/Redis）容量。");
        lines.add("窗口放大后必须确认：下游连接池能承接同等在途请求；不要跟着放大 maxMessagesPerSchedule。");
        return lines;
    }

    private static String trim(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    /**
     * 场景名转成可安全用于目录名的形式。
     */
    private static String safeName(String name) {
        return name == null || name.isBlank()
                ? "unnamed"
                : name.replaceAll("[\\\\/:*?\"<>|\\s]+", "-");
    }

    /**
     * 场景的"命令行等价物"，写进 meta 便于复盘"当时是怎么跑的"。
     */
    private static String[] describeArgs(Scenario scenario) {
        List<String> rendered = new ArrayList<>();
        rendered.add("scenario");
        rendered.add(scenario.source() == null ? "(inline)" : scenario.source().toString());
        rendered.add("defaults=" + Options.describe(scenario.defaults()));
        return rendered.toArray(new String[0]);
    }

    private static List<String> metaBanner(Scenario scenario) {
        List<String> lines = new ArrayList<>();
        lines.add("场景      : " + scenario.name());
        lines.add("步骤数    : " + scenario.steps().size());
        lines.add("全局默认  : " + Options.describe(scenario.defaults()));
        return lines;
    }
}
