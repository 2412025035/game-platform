package com.zyd.game.windowbench.cli;

import com.zyd.game.windowbench.AdapterSkeleton;
import com.zyd.game.windowbench.BenchExecutor;
import com.zyd.game.windowbench.BenchLog;
import com.zyd.game.windowbench.BenchPlan;
import com.zyd.game.windowbench.BenchResult;
import com.zyd.game.windowbench.CliFailure;
import com.zyd.game.windowbench.ConsoleEncoding;
import com.zyd.game.windowbench.MetricGlossary;
import com.zyd.game.windowbench.ModuleAdvisor;
import com.zyd.game.windowbench.ModuleTargets;
import com.zyd.game.windowbench.Options;
import com.zyd.game.windowbench.PlanFactory;
import com.zyd.game.windowbench.Report;
import com.zyd.game.windowbench.RunRecorder;

import com.zyd.game.windowbench.discovery.ModuleScanner;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 窗口容量基准的<b>父进程入口</b>：解析命令行、逐窗口 fork 子进程、汇总结论。
 * <p>
 * 为什么要 fork：窗口来自 {@code actor/actor_runtime.xml}，而它是进程级单例配置；
 * 且 {@code ActorRuntime} 对外不可见（外部无法注入窗口）。所以"换窗口"只能换进程。
 * 本类为每个待测窗口生成一份<b>临时</b>配置并置于子进程 classpath 最前 ——
 * 于是每个窗口都真实地走了"读配置 → 推导窗口 → 建 runtime"这条生产路径。
 *
 * <h2>命令</h2>
 * <pre>
 *   sweep      窗口扫描：量"窗口 - 吞吐"曲线并给出推荐窗口
 *   single     单窗口完整指标
 *   calibrate  由目标吞吐与实测服务时长反推窗口（Little's Law）
 *   moduleGate 固定窗口、只改模块额度：确认瓶颈是不是模块额度
 *   discover   扫描 classpath，列出可压测的 Actor 模块及其公开静态方法
 *   template   生成真实业务负载适配器骨架
 * </pre>
 *
 * <h2>通用选项（--key=value）</h2>
 * <pre>
 *   --windows=16,32,64,128,256,512   sweep 待测窗口
 *   --window=256                     single/moduleGate/calibrate 的窗口
 *   --profile=GLOBAL|SWORN           压哪个档位（两者窗口独立）
 *   --messages=20000                 消息总数
 *   --actors=500                     参与的 actor 数（必须 >= 窗口，否则窗口压不满）
 *   --io=10                          模拟 IO 毫秒；--cpu=200 模拟 CPU 微秒；--cpuPercent=20 走 CPU 的比例
 *   --modulePermit=0                 模块额度（0 = 不绑；moduleGate 用它扫描）
 *   --mailbox=2048                   单 actor 邮箱容量
 *   --timeout=600000                 等待超时（毫秒）
 *   --classpath=&lt;paths&gt;             追加子进程 classpath（接入真实业务时填业务模块的 target/classes）
 *   --adapterClass=com.x.FooLoad     真实业务适配器类名
 *   --adapterSource=/path/FooLoad.java  适配器源码（自动就地编译，无需先手动编译）
 *   --targetQps=20000                calibrate 的目标吞吐
 *   --serviceMs=11                   calibrate 的服务时长（不填则用实测值）
 *   --safety=20                      calibrate 的安全余量百分比
 * </pre>
 */
public final class SingleRunMain {

    /**
     * 当前 XML 配置文件名（与被测框架的约定一致）。
     */
    private static final String CONFIG_RESOURCE = "actor/actor_runtime.xml";

    /**
     * {@code advise} 写进 {@code moduleAdvice.tsv} 与 HTML 报告的列。
     * <p>
     * 列名与 {@link MetricGlossary} 里的词条一一对应：报告里每一列都要能解释"它是什么、怎么读"，
     * 否则看的人只知道"建议额度 96"，不知道为什么是 96。
     */
    private static final String MODULE_ADVICE_HEADER = String.join("\t",
            "模块", "目标QPS", "服务时长ms", "并发需求", "理论额度", "实测拐点",
            "需求额度", "分配额度", "削减", "保障", "负载性质", "依据");

    private SingleRunMain() {
    }

    public static void main(String[] args) {
        // 第一件事：把控制台流统一成 UTF-8。启动器自己的中文输出（含用法说明）也走这两个流，
        // 不先重设就会出现"子进程报告正常、启动器那几行乱码"。
        ConsoleEncoding.apply();
        // 第二件事：装日志设施。必须在 ConsoleEncoding 之后 —— 日志的编码取自当时的 System.out。
        BenchLog.init();
        try {
            run(args);
        } catch (RuntimeException e) {
            // 不许只打 e.getMessage()：框架前置校验抛出来的消息可能是 "1 > 0" 这种，看不懂。
            CliFailure.reportAndExit(commandOf(args), e);
        }
    }

    /**
     * 出错时用来标注"正在跑哪个命令"：无参数时默认是 sweep。
     */
    private static String commandOf(String[] args) {
        if (args.length == 0) {
            return "sweep（未给参数，按默认值）";
        }
        return args[0].startsWith("--") ? "sweep（选项在首位）" : args[0];
    }

    private static void run(String[] args) {
        // 拆子命令：无参数 / 选项在首位 → 默认 subcommand（IDE 里点 Run 就是无参数这种情况）。
        Options.SubCommand parsed = Options.split(args);
        String command = parsed.name();
        args = parsed.args();

        Map<String, String> options = parseOptions(args);
        if (options.containsKey("help")) {
            printUsage();
            return;
        }
        // 先应用 --classpath：discover 要在父进程里扫描它，子进程 classpath 也要拼它。
        Options.applyExtraClasspath(options);
        if (!parsed.explicit()) {
            printDefaultRunNotice(command, options);
        }

        // 留底：整个运行的 stdout/stderr 都会落到 platform-results/<时间戳>-<命令>/report.txt，
        // 这样结论可回看、可对比，而不是只在控制台停留一次。
        Path resultsRoot = options.containsKey("out")
                ? Path.of(options.get("out"))
                : defaultResultsRoot();
        try (RunRecorder recorder = RunRecorder.start(command, resultsRoot, args, List.of(
                "档位      : " + options.getOrDefault("profile", "GLOBAL"),
                "载入类    : " + (options.containsKey("adapterSource")
                        ? options.get("adapterSource")
                        : options.getOrDefault("adapterClass", "内置模拟负载"))))) {
            Report.line("结果留底      : " + recorder.directory().toAbsolutePath());
            dispatch(command, options, recorder);
        } catch (IOException e) {
            throw new IllegalStateException("初始化结果留底失败: " + resultsRoot, e);
        }
    }

    /**
     * 无子命令时的提示：说清"我打算按什么参数跑、怎么改"。
     * <p>
     * 为什么值得单独打一段：IDE 里点 Run 不传参数，是最常见的入口方式，
     * 但它既看不到命令行也看不到用法。不说清"默认跑什么、在哪改"，
     * 用户只能靠猜（实测就是"点了 Run 然后不知道发生了什么"）。
     */
    private static void printDefaultRunNotice(String command, Map<String, String> options) {
        int[] windows = Options.intList(options, "windows", BenchPlan.DEFAULT_WINDOWS);
        Report.line("参数        : 未给命令行参数 → 按默认值跑 " + command);
        Report.line("默认窗口    : " + java.util.Arrays.toString(windows)
                + "（每个窗口 fork 一个 JVM，窗口多则耗时长）");
        Report.line("想改参数    : 命令行加参数（--help 看全部）；"
                + "在 IDE 里改 tools/RunSingle 的 ARGS 常量，或直接在本类的运行配置里填 Program arguments");
        Report.blank();
    }

    /**
     * {@code --help}：把"能跑什么、默认是什么、怎么调"一次说清。
     */
    private static void printUsage() {
        Report.line("""
                windowbench 单次命令模式（进程内 Actor 基准，不连游戏服）

                用法：java -cp <windowbench>/target/classes \\
                        com.zyd.game.windowbench.ClasspathLauncher single <子命令> [选项...]
                      或不给子命令 → 默认 sweep；选项在首位（--io=10）也可以

                子命令：
                  sweep       窗口扫描：逐档位找吞吐平台期，给推荐窗口（默认）
                  single      单个窗口跑一轮，看它的延迟与在管峰值
                  calibrate   按目标吞吐换算所需窗口（Little's Law）
                  moduleGate  扫模块额度，找单模块上限（上限 = 窗口本身）
                  advise      逐模块扫额度，给出"每个模块该拿多少"的建议 + 可粘贴的 XML 片段
                  discover    扫描 classpath，列出可被测模块与入口
                  template    生成业务适配器骨架源码

                常用选项（键名不带 --，值用 = 连接；全部可选）：
                  --windows=16,32,64      sweep 的窗口档位（默认 16,32,64,128,256,512）
                  --window=128            single/calibrate 的窗口
                  --actors=2000           并发 actor 数（应 >= 目标窗口，否则压不满）
                  --messages=200000       总消息数
                  --io=10                 每条消息模拟 IO 毫秒（测窗口容量要用它让消息阻塞）
                  --cpu=200 --cpuPercent=20   每条消息的 CPU 微秒与占比
                  --profile=SWORN         被测档位（GLOBAL / SWORN）
                  --modulePermit=0        模块额度（0 = 不限制）
                  --targets=<file.xml>    advise 的模块清单（name / qps / adapter）
                  --mailbox=2048          单 actor 邮箱容量
                  --adapterClass=...      真实业务适配器类（不填则用内置模拟负载）
                  --adapterSource=...     适配器源码路径（就地编译）
                  --classpath=<paths>     追加子进程 classpath
                  --out=<目录>            留底根目录（默认工作目录下 results）
                  --help                  打印本说明

                结果：每个窗口一行（window/cpu%/吞吐/服务时长/排队/端到端/在管峰值/拒绝数），
                      并写进 platform-results/<时间戳>-<命令>/（meta/report/results.tsv/steps.tsv/conclusion/report.html）。
                退出码：0 正常；1 失败（会打印异常链、出错位置与"怎么调整"）；2 场景断言未通过。
                """);
    }

    /**
     * 默认留底目录：模块的 {@code results} 目录。
     * <p>
     * 正常由 {@link com.zyd.game.windowbench.ClasspathLauncher}
     * 通过 {@code --out=<moduleDir>/results} 注入；
     * 直接跑本类（不经过启动器）时退化为工作目录下的 {@code results}。
     */
    private static Path defaultResultsRoot() {
        return Path.of("results").toAbsolutePath();
    }

    /**
     * 分派到具体命令。
     */
    private static void dispatch(String command, Map<String, String> options, RunRecorder recorder) {
        switch (command) {
            case "sweep" -> sweep(options, recorder);
            case "single" -> single(options, recorder);
            case "calibrate" -> calibrate(options, recorder);
            case "moduleGate" -> moduleGate(options, recorder);
            case "advise" -> advise(options, recorder);
            case "discover" -> ModuleScanner.discover(options, Report.stream());
            case "template" -> template(options);
            default -> throw new IllegalArgumentException(
                    "未知命令: " + command
                            + "（可用: sweep / single / calibrate / moduleGate / advise / discover / template）");
        }
    }

    /**
     * 窗口扫描：逐窗口 fork，输出表格与推荐值。
     */
    private static void sweep(Map<String, String> options, RunRecorder recorder) {
        int[] windows = intList(options, "windows", BenchPlan.DEFAULT_WINDOWS);
        printBanner("窗口扫描", options, windows);

        List<BenchResult> results = new ArrayList<>();
        Report.line(BenchResult.header());
        for (int window : windows) {
            BenchResult result = BenchExecutor.run(PlanFactory.from(options, window));
            results.add(result);
            Report.line(result.row());
            recorder.record(result, "sweep", PlanFactory.profileName(options), PlanFactory.adapterName(options));
        }
        BenchResult.SweepConclusion conclusion = BenchResult.conclude(results, intOption(options, "plateau", 95));
        printConclusion(conclusion);
        recorder.writeConclusion(describeConclusion(conclusion), sweepPreconditions(options));
    }

    /**
     * 结论的文本形式（写进 conclusion.txt）。
     */
    private static String describeConclusion(BenchResult.SweepConclusion conclusion) {
        StringBuilder sb = new StringBuilder();
        if (!conclusion.hasPeak()) {
            return "没有拿到任何结果。";
        }
        BenchResult peak = conclusion.peak();
        sb.append("峰值吞吐  : ").append(fmt(peak.throughputPerSec())).append(" msg/s（窗口 ").append(peak.window()).append("）")
                .append(System.lineSeparator());
        sb.append("是否到平台: ").append(conclusion.plateauReached()).append(System.lineSeparator());
        if (conclusion.recommended() != null) {
            sb.append("推荐窗口  : ").append(conclusion.recommended().window()).append(System.lineSeparator());
        }
        for (String note : conclusion.notes()) {
            sb.append("提示      : ").append(note).append(System.lineSeparator());
        }
        return sb.toString();
    }

    /**
     * 本次结论的适用前提。
     * <p>
     * 必须和结论一起留底：数字脱离前提就会被误用（例如"推荐窗口 252"只在
     * "下游能承接同等在途请求"的前提下成立）。
     */
    private static List<String> sweepPreconditions(Map<String, String> options) {
        List<String> lines = new ArrayList<>();
        lines.add("窗口口径：Little's Law，窗口 ≈ 目标吞吐 × 单条消息服务时长；不是按核数推导。");
        lines.add("本机核数 = " + Runtime.getRuntime().availableProcessors()
                + "；真正并行度还受 carrier 池限制"
                + "（jdk.virtualThreadScheduler.parallelism 默认 = 核数）。");
        lines.add("模块额度按 registration 声明的值原样生效，约束只有一条："
                + "同一窗口下 Σ(各模块 permit) ≤ 窗口，否则注册即抛异常。"
                + "因此单模块上限 = 窗口本身（可以占满），不存在\"窗口/分母\"的隐式折算。");
        lines.add("评估生产效果请用 moduleGate 命令扫模块额度。");
        lines.add("模拟负载的\"服务时长\"是基准自造的 IO/CPU；换成真实业务负载后该指标不可用，"
                + "需要业务侧埋点数据来换算窗口。");
        if (options.containsKey("adapterSource") || options.containsKey("adapterClass")) {
            lines.add("本次使用真实业务负载：写操作会真实落库（累加型），请确认压测账号与库。");
        } else {
            lines.add("本次使用内置模拟负载：数值反映框架与调度能力，不含真实下游（DB/Redis）容量。");
        }
        lines.add("窗口放大后必须确认：下游连接池能承接同等在途请求；不要跟着放大 maxMessagesPerSchedule。");
        return lines;
    }

    /**
     * 单窗口完整指标。
     */
    private static void single(Map<String, String> options, RunRecorder recorder) {
        BenchPlan plan = PlanFactory.from(options, intOption(options, "window", 256));
        printBanner("单窗口运行", options, null);
        BenchResult result = BenchExecutor.run(plan);
        Report.line(result.summary());
        recorder.record(result, "single", PlanFactory.profileName(options), PlanFactory.adapterName(options));
        recorder.writeConclusion(result.summary(), sweepPreconditions(options));
    }

    /**
     * 标定：用大窗口量出真实服务时长，再按目标吞吐反推窗口。
     * <p>
     * 用大窗口测量是刻意的：窗口大时排队接近 0，端到端 ≈ 服务时长；
     * 若用小窗口测，测到的是"服务 + 排队"，会把窗口算大。
     */
    private static void calibrate(Map<String, String> options, RunRecorder recorder) {
        int targetQps = intOption(options, "targetQps", 20_000);
        int safety = intOption(options, "safety", 20);
        Double serviceMs = doubleOption(options, "serviceMs");

        if (serviceMs == null) {
            int probeWindow = intOption(options, "window", 512);
            printBanner("标定测量（用大窗口量出真实服务时长）", options, null);
            BenchResult measured = BenchExecutor.run(PlanFactory.from(options, probeWindow));
            Report.line(measured.summary());
            recorder.record(measured, "calibrate-probe",
                    PlanFactory.profileName(options), PlanFactory.adapterName(options));
            if (!measured.serviceTimingAvailable()) {
                throw new IllegalStateException(
                        "当前负载是真实业务适配器，基准无法拆出服务时长。请用业务侧埋点数据作为 --serviceMs，"
                                + "或先用模拟负载标定框架自身的服务时长，再按比例估算。");
            }
            serviceMs = measured.serviceMedianMs();
            Report.line("测得服务时长 P50 = " + fmt(serviceMs) + " ms（这就是 Little's Law 要的那个数，不含排队）");
            Report.blank();
        }

        int recommended = BenchResult.calibrateWindow(targetQps, serviceMs, safety);
        int cores = Runtime.getRuntime().availableProcessors();
        Report.line("== 窗口标定 ==");
        Report.line("目标吞吐      : " + targetQps + " msg/s");
        Report.line("服务时长      : " + fmt(serviceMs) + " ms");
        Report.line("安全余量      : " + safety + " %");
        Report.line("公式          : 窗口 = 吞吐 x 服务时长(秒) x (1 + 余量)");
        Report.line("推荐窗口      : " + recommended + "（本档位）");
        Report.line("换算成 XML    : 本机 " + cores + " 核 -> windowFactor = "
                + BenchResult.windowFactorFor(recommended, cores)
                + "（注意框架还有 MIN_AUTO_WINDOW_FACTOR=32 的下界：配得比它小会按下界生效）");
        Report.blank();
        Report.line("下一步建议：用 sweep 在推荐窗口附近验证（--windows="
                + Math.max(1, recommended / 2) + "," + recommended + "," + (recommended * 2) + "）");
        recorder.writeConclusion(
                "目标吞吐 = " + targetQps + " msg/s"
                        + System.lineSeparator()
                        + "服务时长 = " + fmt(serviceMs) + " ms"
                        + System.lineSeparator()
                        + "安全余量 = " + safety + " %"
                        + System.lineSeparator()
                        + "推荐窗口 = " + recommended
                        + System.lineSeparator()
                        + "换算 windowFactor = " + BenchResult.windowFactorFor(recommended, cores),
                List.of("服务时长若来自模拟负载，只代表框架与调度开销，不含真实下游容量。",
                        "真实业务负载请用业务侧埋点的服务时长（--serviceMs），不要用端到端延迟。",
                        "框架有 MIN_AUTO_WINDOW_FACTOR=32 的下界；想压到更小要显式写 maxConcurrentTasks。"));
    }

    /**
     * 模块额度闸门：固定窗口，只改模块额度。
     * <p>
     * 用途：窗口已经够大但吞吐上不去时，确认是不是模块额度在拦。
     * 典型现象是"窗口从 32 提到 1024，吞吐几乎不变"。
     */
    private static void moduleGate(Map<String, String> options, RunRecorder recorder) {
        int window = intOption(options, "window", 512);
        int[] permits = intList(options, "permits", new int[]{1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024, 2048, 4096, 8192, 16384});
        // 闸门必须加在"负载真正投进的模块"上。配了适配器又不给 --targetModule 时
        // gateModule 会直接抛错，而不是把额度加到驱动模块上给出假曲线（见该方法注释）。
        String gateModule = PlanFactory.gateModule(options);
        printBanner("模块额度闸门（窗口固定 " + window + "，permits=0 表示不绑，被测模块=" + gateModule + "）",
                options, permits);
        Report.line(BenchResult.header());
        for (int permit : permits) {
            BenchResult result = BenchExecutor.run(PlanFactory.from(options, window)
                    .withModulePermit(permit)
                    .withTargetModule(gateModule));
            Report.line(result.row() + "   <- modulePermit=" + (permit <= 0 ? "无" : permit));
            // 额度判据必须就地打出来：判"额度够不够"看的是 denied（唯一"确定不够"的证据）
            // 与 peak（区间高水位），它们都不在 row() 里。只打吞吐的话，读的人只能靠
            // "吞吐涨不动了"去猜 —— 而那正是"平台期在窗口还是在下游"分不清的那个坑。
            String modulePermit = result.targetModulePermitSummary();
            if (!modulePermit.isEmpty()) {
                Report.line("        被测模块 " + modulePermit);
            }
            // 运行太短 = 测到的是 JIT 预热，不是稳态。必须就地喊出来：
            // 短跑的"平台期"看起来完全正常（数字稳定、曲线平滑），但会把额度需求低估近 5 倍
            // （实测：同一配置 200k 条 → 36 万 msg/s，40M 条 → 174 万 msg/s）。
            if (result.warmupDominated()) {
                Report.line("        注意: 本次只跑了 " + Math.round(result.wallMs())
                        + " ms（< " + BenchResult.MIN_STEADY_STATE_MILLIS
                        + " ms）—— 这是 JIT 预热，不是稳态；这份数字不能用来定额度，"
                        + "请把 --messages 加大到能跑 20~30 秒后重测");
            }
            recorder.record(result, "modulePermit=" + (permit <= 0 ? "unbounded" : permit),
                    PlanFactory.profileName(options), PlanFactory.adapterName(options));
        }
        Report.blank();
        Report.line("读法：吞吐随 modulePermit 上升、到某值后不再涨 ——");
        Report.line("      最后那个值就是 " + gateModule + " 这个模块真正需要的额度（再大只会占更多窗口）。");
        Report.line("      判据是「被测模块」行里的 denied / peak，不是峰值在管数 peakRun：");
        Report.line("        denied > 0                → 曾经被额度挡过；但「加大」还要同时满足下一条判据");
        Report.line("        denied=0 且 peak=0        → 数据不足，既不能加大也不能调小（先确认有没有流量）；");
        Report.line("        denied=0 且 peak>=1 且 peak*2 <= permit → 额度有富余，可调小；");
        Report.line("        source=default(Common)    → 这个值不是给本模块定的，只是继承了 Common。");
        Report.line("      不要只看吞吐曲线：吞吐到平台期 ≠ 额度够，要同时看 denied 是否归零。");
        Report.line("      也别相信太短的运行：同一配置下 20 万条（0.5 秒）测到 36 万 msg/s，");
        Report.line("      4000 万条（23 秒）测到 174 万 msg/s —— 差 4.8 倍，全部来自 JIT 预热。");
        Report.line("      跑不到 5 秒的运行会在结果行下面直接打「这是 JIT 预热」的警告，");
        Report.line("      那种数字不能用来定额度（稳态建议跑 20~30 秒）。");
        Report.line("      也别看 usage：它是收尾时刻的瞬时采样，收尾时在途必然接近 0（实测 512 档 usage=0% 而 peak=512）。");
        Report.line("      注意 peak 是「本段区间的高水位」，是收尾时刻的快照；");
        Report.line("      想按周期看它请开上报（-Dcom.zyd.game.actor.observe=true 已在本次参数里）。");
        Report.blank();
        Report.line("注意：单模块上限就是窗口本身（可以占满整窗），不存在隐式的「窗口/分母」折算；");
        Report.line("      唯一约束是同一窗口下 Σ(各模块 permit) ≤ 窗口，超了注册时就抛异常。");
        Report.line("      所以上面扫到的「需要的额度」可以直接当成该模块的 permit 值，");
        Report.line("      但多个模块共用同一个窗口时，要先扣掉别的模块已占的额度。");
        recorder.writeConclusion(
                "窗口固定 = " + window + "，对模块 " + gateModule + " 逐个扫描额度（见 results.tsv）",
                List.of("单模块上限 = 窗口本身；约束是同一窗口下 Σ(permit) ≤ 窗口。",
                        "闸门加在模块 " + gateModule + " 上；配了适配器时必须用 --targetModule 指定它。",
                        "吞吐随额度上升至某值后不再涨 —— 那个值就是该负载真正需要的模块额度"
                                + "（必须在稳态下测：跑不到 5 秒的是 JIT 预热，会把需求低估近 5 倍）。",
                        "判据是报告里「被测模块」行的 denied / peak，不是 peakRunning："
                                + "denied>0 = 不够；denied=0 且 peak=0 = 数据不足（别动）；"
                                + "denied=0 且 peak>=1 且 peak*2<=permit = 有富余。",
                        "source=default(Common) 说明这个 permit 不是给本模块配的，只是继承默认值。"));
    }

    /**
     * <b>模块额度建议</b>：逐模块扫额度 → 按"实测拐点 vs 理论需求"给出建议额度与可直接粘贴的 XML 片段。
     * <p>
     * 与 {@link #moduleGate} 的分工：{@code moduleGate} 固定一个负载、扫<b>额度闸门本身</b>的规律
     * （它扫的是基准自己的驱动模块），回答"额度是不是在拦"；
     * 本命令面向<b>一批真实业务模块</b>，回答"每个模块各该拿多少"——
     * 它是 {@code <Module name="..." maxConcurrentTasks="..."/>} 这个配置面的产出端。
     * <p>
     * 每个模块独立扫描，因此没有计入模块之间的窗口挤占（建议里会写明这一点）：
     * 混压要等"多模块同时压"的能力，在那之前，"建议额度之和 ≤ 窗口"是必须人工满足的硬前提。
     */
    private static void advise(Map<String, String> options, RunRecorder recorder) {
        String file = options.get("targets");
        if (file == null || file.isBlank()) {
            throw new IllegalArgumentException(
                    "advise 需要 --targets=<模块清单.xml>（示例见 targets/example-modules.xml；"
                            + "清单里要写每个模块的 name、目标 qps，以及驱动它的 adapterClass/adapterSource）");
        }
        ModuleTargets targets;
        try {
            targets = ModuleTargets.load(Path.of(file));
        } catch (IOException e) {
            throw new IllegalStateException("读模块清单失败: " + Path.of(file).toAbsolutePath(), e);
        }
        int safety = intOption(options, "safety", targets.safetyPercent());

        int totalRuns = 0;
        for (ModuleTargets.Target target : targets.targets()) {
            totalRuns += target.permits().length;
        }
        printBanner("模块额度建议（逐模块扫额度）", options, null);
        Report.line("模块清单      : " + Path.of(file).toAbsolutePath());
        Report.line("目标总速率    : " + targets.totalQps() + " 消息/秒（安全余量 " + safety + "%）");
        Report.line("单模块上限    : 窗口本身（" + targets.targets().get(0).window()
                + "）；同一窗口下 Σ(permit) 不得超过窗口");
        Report.line("将运行        : " + targets.targets().size() + " 个模块 × 各自额度档位 = "
                + totalRuns + " 次子进程运行（每次一个独立 JVM）");
        Report.blank();

        List<ModuleAdvisor.ModuleInput> inputs = new ArrayList<>();
        for (ModuleTargets.Target target : targets.targets()) {
            Report.line("──── 模块 " + target.name() + "：窗口 " + target.window()
                    + "，目标 " + target.targetQps() + " 消息/秒，额度档位 "
                    + Arrays.toString(target.permits()) + " ────");
            Report.line(BenchResult.header());
            List<ModuleAdvisor.Point> points = new ArrayList<>();
            for (int permit : target.permits()) {
                BenchResult result = BenchExecutor.run(planFor(options, target, permit));
                Report.line(result.row() + "   <- " + target.name() + " permit="
                        + (permit <= 0 ? "无（不限制）" : permit));
                recorder.record(result, "advise:" + target.name() + ":permit="
                                + (permit <= 0 ? "unbounded" : permit),
                        PlanFactory.profileName(options), PlanFactory.adapterName(targetOptions(options, target)));
                points.add(new ModuleAdvisor.Point(permit, result));
            }
            inputs.add(new ModuleAdvisor.ModuleInput(target.name(), target.targetQps(), points));
            Report.blank();
        }

        ModuleAdvisor.Report advice = ModuleAdvisor.advise(
                intOption(options, "window", targets.targets().get(0).window()),
                safety, inputs);
        printAdvice(advice);
        for (ModuleAdvisor.Advice entry : advice.advices()) {
            recorder.recordRow("moduleAdvice", MODULE_ADVICE_HEADER,
                    moduleAdviceRow(entry, advice.allocationOf(entry.module())));
        }
        recorder.recordText("模块额度建议（可直接粘贴进 actor_runtime.xml）", advice.xmlSnippet());
        recorder.writeConclusion(describeAdvice(advice), advicePreconditions(advice, targets));
    }

    /**
     * 单个模块在某个额度档位下的计划。
     * <p>
     * 两处关键映射：{@code withTargetModule} 把额度闸门对准<b>这个业务模块</b>
     * （子进程临时配置会为该模块写 {@code <Module>} 覆盖），
     * 适配器则换成驱动该模块的那一个 —— 否则所有模块都会被"同一个适配器"压成同一个东西。
     */
    private static BenchPlan planFor(Map<String, String> options, ModuleTargets.Target target, int permit) {
        return PlanFactory.from(targetOptions(options, target), target.window())
                .withModulePermit(permit)
                .withTargetModule(target.name());
    }

    /**
     * 该模块的选项：全局选项 + 清单里给这个模块的适配器覆盖。
     */
    private static Map<String, String> targetOptions(Map<String, String> options, ModuleTargets.Target target) {
        Map<String, String> merged = new java.util.LinkedHashMap<>(options);
        if (target.adapterClass() != null) {
            merged.put("adapterClass", target.adapterClass());
            merged.remove("adapterSource");
        } else if (target.adapterSource() != null) {
            merged.put("adapterSource", target.adapterSource());
            merged.remove("adapterClass");
        } else {
            // 清单没给适配器 = 用内置模拟负载（演练/自检）：此时必须清掉全局的，否则会压错模块。
            merged.remove("adapterClass");
            merged.remove("adapterSource");
        }
        return merged;
    }

    /**
     * 建议表格 + 分配结果 + 全局提醒 + 逐模块提醒 + 可直接粘贴的 XML 片段。
     */
    private static void printAdvice(ModuleAdvisor.Report advice) {
        Report.line("== 建议额度 ==");
        Report.block(advice.toTable());
        Report.line("（需求额度 = max(理论需求, 实测拐点)，上限为 单模块上限 = 窗口本身 = "
                + advice.window() + "；分配额度 = 在窗口内实际能给的值）");
        Report.blank();
        for (ModuleAdvisor.Advice entry : advice.advices()) {
            Report.line("模块 " + entry.module() + " 依据: " + entry.rationale());
        }
        Report.blank();
        Report.line("== 窗口分配 ==");
        Report.line("平均并发需求  : " + advice.totalConcurrentDemand()
                + "（口径 Σ λᵢ × Sᵢ，即平均同时有几条消息在途 —— 这才是“窗口够不够”的判据）");
        Report.line("窗口余量      : " + advice.windowHeadroom() + " / " + advice.window()
                + "（余量为负说明装不下，一定会互相挤占）");
        Report.line("窗口能承受的  : 约 " + advice.sustainableTotalQps()
                + " 消息/秒（按当前加权平均服务时长；λ 要涨时看这个数）");
        Report.line("需求额度合计  : " + advice.totalRecommendedPermit()
                + "（窗口 " + advice.window() + "，单模块上限 " + advice.perModuleLimit()
                + "；额度之和大于窗口只说明它们不能同时到上限）");
        Report.line("分配额度合计  : " + advice.allocatedTotal()
                + (advice.allocationFitsWindow() ? "（窗口够用，无削减）" : "（额度装不下，已按规则削减）"));
        int cores = Runtime.getRuntime().availableProcessors();
        if (!advice.allocationFitsWindow()) {
            Report.line("若要不削减    : 窗口至少 " + advice.totalRecommendedPermit()
                    + "（本机 " + cores + " 核 → windowFactor ≥ " + advice.windowFactorFor(cores) + "）");
        }
        for (ModuleAdvisor.Allocation entry : advice.allocation()) {
            Report.line("  " + entry.module() + "：需求 " + entry.need() + " → 分配 " + entry.granted()
                    + "（最低可用 " + entry.minimum() + "，保障优先级 " + entry.protection() + "）"
                    + (entry.belowMinimum() ? "  ← 会排队" : (entry.cut() ? "  ← 已削余量" : "")));
        }
        Report.blank();
        Report.line("== 全局检查 ==");
        for (String note : advice.notes()) {
            Report.line("提示          : " + note);
        }
        List<String> warnings = new ArrayList<>();
        for (ModuleAdvisor.Advice entry : advice.advices()) {
            for (String warning : entry.warnings()) {
                warnings.add(entry.module() + ": " + warning);
            }
        }
        if (!warnings.isEmpty()) {
            Report.line("需要留意的    :");
            for (String warning : warnings) {
                Report.line("  - " + warning);
            }
        }
        Report.blank();
        Report.line("== 可直接粘贴进 actor_runtime.xml ==");
        Report.block(advice.xmlSnippet());
    }

    private static String moduleAdviceRow(ModuleAdvisor.Advice advice, ModuleAdvisor.Allocation allocation) {
        return String.join("\t",
                advice.module(),
                String.valueOf(advice.targetQps()),
                String.format(Locale.ROOT, "%.2f", advice.serviceMillis()),
                String.valueOf(advice.concurrentDemand()),
                String.valueOf(advice.theoreticalPermit()),
                advice.kneePermit() > 0 ? String.valueOf(advice.kneePermit()) : "unbounded",
                String.valueOf(advice.recommendedPermit()),
                allocation == null ? "" : String.valueOf(allocation.granted()),
                allocation == null ? "" : (allocation.belowMinimum() ? "会排队" : (allocation.cut() ? "已削余量" : "")),
                advice.protection(),
                advice.loadNature(),
                advice.rationale());
    }

    private static String describeAdvice(ModuleAdvisor.Report advice) {
        StringBuilder sb = new StringBuilder();
        sb.append("目标总速率 = ").append(advice.totalQps()).append(" 消息/秒")
                .append(System.lineSeparator())
                .append("平均并发需求合计 = ").append(advice.totalConcurrentDemand())
                .append("（Σ λᵢ × Sᵢ）；窗口 = ").append(advice.window())
                .append("，余量 = ").append(advice.windowHeadroom())
                .append(System.lineSeparator())
                .append("窗口最多承受约 ").append(advice.sustainableTotalQps()).append(" 消息/秒")
                .append(System.lineSeparator())
                .append("需求额度合计 = ").append(advice.totalRecommendedPermit())
                .append("；分配额度合计 = ").append(advice.allocatedTotal())
                .append("（单模块上限 ").append(advice.perModuleLimit()).append("）")
                .append(System.lineSeparator());
        for (ModuleAdvisor.Allocation entry : advice.allocation()) {
            sb.append("  ").append(entry.module()).append("：需求 ").append(entry.need())
                    .append(" → 分配 ").append(entry.granted())
                    .append(entry.belowMinimum() ? "（会排队）" : (entry.cut() ? "（已削余量）" : ""))
                    .append(System.lineSeparator());
        }
        sb.append(System.lineSeparator()).append(advice.xmlSnippet());
        return sb.toString();
    }

    private static List<String> advicePreconditions(ModuleAdvisor.Report advice, ModuleTargets targets) {
        List<String> lines = new ArrayList<>();
        lines.add("目标到达率 λ 来自清单里的 qps/weight，必须取自业务埋点或线上统计；"
                + "λ 错了建议额度就跟着错（本工具不猜 λ）。");
        lines.add("每个模块是独立实测的：分配按“最低可用额度（实测拐点）优先、余量按需求比例分”算出，"
                + "但**没有实测过**这些模块同时跑时的互相挤占。");
        lines.add("窗口容量判据是平均并发需求 Σ λᵢ × Sᵢ（Little's Law）：它超过窗口就一定有人排队；"
                + "“额度之和 ≤ 窗口”是另一回事（额度是各模块并发上限，不能同时到上限不等于窗口不够）。");
        lines.add("还有第三个约束：单个模块的额度上限 = 窗口本身。"
                + "但这不代表可以随便给满：同一窗口下 Σ(各模块 permit) ≤ 窗口 是硬约束，"
                + "给某个模块接近整窗的额度，就等于挤掉同窗口其它模块的额度（会让它们排队）。");
        lines.add("S 是各模块独立实测的：它们同时跑时 CPU/下游会互相争用，实际 S 会变大 —— "
                + "所以窗口余量不要吃干净，尤其当有模块是 CPU 饱和的时候。");
        lines.add("分配额度合计 不超过 窗口是硬约束；若分配表里出现“会排队”，说明窗口连最低可用额度都装不下，"
                + "必须提高窗口（结论里给了所需的 windowFactor），而不是继续削额度。");
        lines.add("理论需求用 Little's Law（额度 ≈ λ × S × (1+余量)）；"
                + "S 取自实测：内置模拟负载用框架服务时长，真实业务负载用“不限制档位的端到端 P50”"
                + "（偏大 → 建议偏保守）。");
        lines.add("单模块上限 = 窗口本身；真正要守住的是 Σ(permit) ≤ 窗口，"
                + "以及给满某模块后同窗口其它模块还剩多少。");
        if (targets.targets().stream().anyMatch(t -> t.adapterClass() == null && t.adapterSource() == null)) {
            lines.add("清单里有模块没给适配器，它们用内置模拟负载驱动 —— 数值只反映框架与调度能力，"
                    + "不代表该业务模块的真实额度需求。");
        }
        lines.add("本命令不自动改配置：建议要经评审后手工写进 actor_runtime.xml，并保留改动记录。");
        return lines;
    }

    /**
     * 生成真实业务负载适配器骨架。
     * <p>
     * 日常使用请直接在 IDE 里运行 {@code tools.GenerateAdapterSkeleton}（参数写在代码里，
     * 点一下就行）；这个子命令保留给脚本化/流水线场景，两者共用 {@link AdapterSkeleton} 的模板。
     */
    private static void template(Map<String, String> options) {
        String className = options.getOrDefault("adapterClass", "bench.MyServiceLoad");
        String out = options.getOrDefault("out", className.substring(className.lastIndexOf('.') + 1) + ".java");
        String prepareCall = options.getOrDefault("prepare", "// TODO 注册模块（幂等）并预热下游连接");
        String bodyCall = options.getOrDefault("body", "return CompletableFuture.completedFuture(null);");
        Path target = Path.of(out);
        try {
            Path written = AdapterSkeleton.write(
                    new AdapterSkeleton.Spec(className, prepareCall, bodyCall, options.get("note")),
                    target);
            Report.line("已生成适配器骨架: " + written);
        } catch (IOException e) {
            throw new IllegalStateException("写模板失败: " + target, e);
        }
        Report.line("下一步：");
        Report.line("  1. 打开它，把 prepare / submit 换成你的业务调用");
        Report.line("     （用 discover 命令可以看到可压的模块与方法）");
        Report.line("  2. 跑: ClasspathLauncher sweep --adapterSource=" + target
                + " --classpath=<你的业务模块>/target/classes");
        Report.blank();
        Report.line("提示：IDE 里点运行 tools.GenerateAdapterSkeleton 更省事（参数写在代码里）。");
    }

    /**
     * 追加 classpath 的系统属性名。
     * <p>
     * 用系统属性而不是静态字段：子进程是独立 JVM，只有命令行才能把信息带过去；
     * 而父进程自己拼 child classpath（ ）与 {@code discover} 的扫描
     * 都读同一个属性，避免"两处各记一份、改一处漏一处"。
     */
    static final String EXTRA_CLASSPATH_PROPERTY = Options.EXTRA_CLASSPATH_PROPERTY;

    private static void printBanner(String title, Map<String, String> options, int[] values) {
        Report.line("================================================================");
        Report.line(" " + title);
        Report.line(" 本机核数     : " + Runtime.getRuntime().availableProcessors()
                + "（carrier 池默认 = 核数，是真正并行的上限）");
        Report.line(" 档位         : " + options.getOrDefault("profile", "GLOBAL"));
        Report.line(" 负载         : io=" + options.getOrDefault("io", "10") + "ms"
                + " cpu=" + options.getOrDefault("cpu", "0") + "us@" + options.getOrDefault("cpuPercent", "0") + "%"
                + " messages=" + options.getOrDefault("messages", "20000")
                + " actors=" + options.getOrDefault("actors", "500"));
        if (options.containsKey("adapterSource") || options.containsKey("adapterClass")) {
            Report.line(" 真实业务负载 : " + options.getOrDefault("adapterSource", options.get("adapterClass")));
        }
        if (values != null) {
            StringBuilder sb = new StringBuilder();
            for (int value : values) {
                sb.append(sb.length() == 0 ? "" : ",").append(value);
            }
            Report.line(" 待测取值     : " + sb);
        }
        Report.line(" 每个窗口单独 fork 一个 JVM（配置是进程级单例，且窗口必须精确可控）");
        Report.line(" 模块额度     : " + (options.containsKey("modulePermit")
                ? options.get("modulePermit") + "（本命令显式指定）"
                : options.containsKey("permits")
                ? "本命令按 " + options.get("permits") + " 逐个扫描（0 = 不人为限制）"
                : "不人为限制（测试配置给被测模块接近整窗的额度，"
                + "好让窗口能被压满；生产上同一窗口若还有别的模块，就得按 Σ ≤ 窗口 分摊）"));
        Report.line("================================================================");
    }

    private static void printConclusion(BenchResult.SweepConclusion conclusion) {
        Report.blank();
        Report.line("== 结论 ==");
        if (!conclusion.hasPeak()) {
            Report.line("没有拿到任何结果。");
            return;
        }
        BenchResult peak = conclusion.peak();
        Report.line("峰值吞吐      : " + fmt(peak.throughputPerSec()) + " msg/s（窗口 " + peak.window()
                + "，CPU 峰值 " + fmt(peak.processCpuMaxPercent()) + " %）");
        Report.line("是否到平台期  : " + (conclusion.plateauReached()
                ? "是（再加窗口吞吐也不再涨）"
                : "否（曲线仍在上升，最大窗口仍不够）"));
        if (conclusion.recommended() != null) {
            BenchResult recommended = conclusion.recommended();
            String prefix = conclusion.plateauReached() ? "推荐窗口      : " : "已测范围内最小可接受窗口: ";
            Report.line(prefix + recommended.window()
                    + "（吞吐 " + fmt(recommended.throughputPerSec()) + " msg/s = 峰值的 "
                    + fmt(recommended.throughputPerSec() * 100.0d / peak.throughputPerSec()) + "%）");
            int cores = Runtime.getRuntime().availableProcessors();
            Report.line("换算成 XML    : 本机 " + cores + " 核 -> 该档位 windowFactor = "
                    + BenchResult.windowFactorFor(recommended.window(), cores));
        }
        for (String note : conclusion.notes()) {
            Report.line("提示          : " + note);
        }
    }

    /**
     * 解析命令行参数；实现统一放在 {@link Options}（编排器也用同一份）。
     */
    private static Map<String, String> parseOptions(String[] args) {
        return Options.parse(args);
    }

    private static int intOption(Map<String, String> options, String key, int defaultValue) {
        return Options.intOf(options, key, defaultValue);
    }

    private static long longOption(Map<String, String> options, String key, long defaultValue) {
        return Options.longOf(options, key, defaultValue);
    }

    private static Double doubleOption(Map<String, String> options, String key) {
        return Options.doubleOrNull(options, key);
    }

    private static int[] intList(Map<String, String> options, String key, int[] defaultValue) {
        return Options.intList(options, key, defaultValue);
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }
}
