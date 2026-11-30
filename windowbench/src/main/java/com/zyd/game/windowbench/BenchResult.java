package com.zyd.game.windowbench;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 一次基准运行的观测结果（不可变），含父子进程之间的编解码。
 * <p>
 * <b>三类延迟必须分开看</b>，混在一起会得出错误的窗口结论：
 * <ul>
 *   <li><b>服务时长</b> {@link #serviceP50Us()}：消息体自身耗时。这是 Little's Law 的输入
 *       （{@code 窗口 = 目标吞吐 × 服务时长}）。只有"框架驱动消息体"的模拟负载才拿得到；</li>
 *   <li><b>排队等待</b> {@link #queueP99Ms()}：提交 → 消息体开始执行。这是"窗口够不够"的直接证据 ——
 *       窗口偏小时它显著抬升，而服务时长不变；</li>
 *   <li><b>端到端</b> {@link #e2eP99Ms()}：提交 → 完成，业务真正感知的延迟。
 *       真实业务负载只有这一个指标（无法在业务 actor 内部埋点）。</li>
 * </ul>
 * 另有三个"系统是否已到极限"的信号：{@link #processCpuMaxPercent()}（CPU 是否饱和）、
 * {@link #rejected()}（背压是否发生）、{@link #peakRunning()}（窗口是否真被压满）。
 * <p>
 * 注意"在管峰值"这个名字过去写成 {@code peakInFlight()}，而 record 组件的实际名字是
 * {@link #peakRunning()}，导致 javadoc 里的链接是断的（doclint 会直接报 error:
 * reference not found）。改注释时请以 {@code javadoc -Xdoclint:all,-missing} 为准。
 */
public record BenchResult(
        int window,
        int actors,
        int messages,
        int accepted,
        int completed,
        int rejected,
        boolean incomplete,
        double wallMs,
        double throughputPerSec,
        long serviceP50Us,
        long serviceP99Us,
        long queueP50Ms,
        long queueP99Ms,
        long e2eP50Ms,
        long e2eP99Ms,
        long e2eMaxMs,
        int peakRunning,
        double processCpuMaxPercent,
        int mailboxCount,
        boolean serviceTimingAvailable,
        String statsSummary
) {
    /**
     * 子进程向父进程回传结果的协议前缀。
     * <p>
     * 用"前缀 + key=value"而不是 JSON：不引入任何依赖，且人工也能直接阅读子进程的原始输出。
     */
    public static final String RESULT_PREFIX = "WINDOWBENCH_RESULT ";

    /**
     * {@code stats} 里"被测模块额度快照"那一段的起始标记（形如
     * {@code "… | 被测模块 module=sworn_team, …"}）。
     * <p>
     * 单独抽成常量是因为它有<b>两个</b>使用者：{@link BenchRunner#statsSummary}（拼装）
     * 与 {@link #targetModulePermitSummary()}（摘取）。各写一份字面量必然漂移，
     * 而漂移的表现是"摘取静默返回空串"—— 额度那一行凭空消失，看起来像"这个模块没有额度观测"。
     */
    public static final String TARGET_MODULE_MARKER = "| 被测模块 ";

    /**
     * 结果行必须出现的字段（与 {@link #encode()} 一一对应）。
     * <p>
     * 为什么要把这份清单写死并逐字段校验：{@link #decode(String)} 过去用
     * {@code fields.getOrDefault(key, "0")}，于是子进程输出<b>少一个字段</b>（改名、条件输出、
     * 输出被截断）时，父进程会把 0 当成实测值写进表格、{@code history.tsv} 与结论。后果不是"报错"，
     * 而是"看起来完美的错数字"，例如：
     * <ul>
     *   <li>{@code rejected} 缺失 → 0 → 场景里 {@code <expect metric="rejected" equals="0"/>} 静默通过；</li>
     *   <li>{@code queueP99ms} 缺失 → 0 → "窗口够不够"的直接证据变成完美；</li>
     *   <li>{@code cpuMax} 缺失 → 0 → 触发"CPU 不高，瓶颈不在 CPU"的错误建议。</li>
     * </ul>
     * 父子两端是同一次构建的两半，缺字段只可能是契约破了，必须当场炸掉。
     */
    private static final List<String> REQUIRED_FIELDS = List.of(
            "window", "actors", "messages", "accepted", "completed", "rejected", "incomplete",
            "wallMs", "throughput", "serviceP50us", "serviceP99us", "queueP50ms", "queueP99ms",
            "e2eP50ms", "e2eP99ms", "e2eMaxMs", "peakRunning", "cpuMax", "mailboxes", "serviceTiming");

    /**
     * 错误信息里带上原始行（便于定位），但截断，避免把整段 runtime 快照写入日志。
     */
    private static final int RAW_LINE_LIMIT = 240;

    /**
     * 序列化成一行（子进程用）。
     */
    public String encode() {
        StringBuilder sb = new StringBuilder(RESULT_PREFIX);
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("window", window);
        fields.put("actors", actors);
        fields.put("messages", messages);
        fields.put("accepted", accepted);
        fields.put("completed", completed);
        fields.put("rejected", rejected);
        fields.put("incomplete", incomplete);
        fields.put("wallMs", wallMs);
        fields.put("throughput", throughputPerSec);
        fields.put("serviceP50us", serviceP50Us);
        fields.put("serviceP99us", serviceP99Us);
        fields.put("queueP50ms", queueP50Ms);
        fields.put("queueP99ms", queueP99Ms);
        fields.put("e2eP50ms", e2eP50Ms);
        fields.put("e2eP99ms", e2eP99Ms);
        fields.put("e2eMaxMs", e2eMaxMs);
        fields.put("peakRunning", peakRunning);
        fields.put("cpuMax", processCpuMaxPercent);
        fields.put("mailboxes", mailboxCount);
        fields.put("serviceTiming", serviceTimingAvailable);
        for (Map.Entry<String, Object> entry : fields.entrySet()) {
            sb.append(entry.getKey()).append('=').append(entry.getValue()).append(' ');
        }
        // 快照里含空格，放到最后并用引号包住，避免破坏 key=value 解析。
        sb.append("stats=\"").append(statsSummary == null ? "" : statsSummary).append('"');
        return sb.toString();
    }

    /**
     * 解析子进程输出的一行（父进程用）；非结果行返回 null。
     */
    public static BenchResult decode(String line) {
        if (line == null || !line.startsWith(RESULT_PREFIX)) {
            return null;
        }
        String body = line.substring(RESULT_PREFIX.length());
        Map<String, String> fields = new LinkedHashMap<>();
        // 先摘掉带引号的 stats，再按空格切分剩下的 key=value。
        int statsStart = body.indexOf("stats=\"");
        String stats = "";
        if (statsStart < 0) {
            throw new IllegalStateException("结果行缺少 stats=\"…\" 段（子进程输出格式变了？）: "
                    + raw(line));
        }
        int statsEnd = body.lastIndexOf('"');
        if (statsEnd < statsStart + 7) {
            // 注意用 "<" 而不是 "<="：statsStart+7 是内容的第一个字符位置，
            // 内容为空（stats=""）时 statsEnd 正好等于它，是合法的。
            throw new IllegalStateException("结果行的 stats 段引号不配对或内容缺失（子进程输出被截断？）: "
                    + raw(line));
        }
        stats = body.substring(statsStart + 7, statsEnd);
        body = body.substring(0, statsStart);
        for (String token : body.trim().split("\\s+")) {
            int eq = token.indexOf('=');
            if (eq > 0) {
                fields.put(token.substring(0, eq), token.substring(eq + 1));
            }
        }
        return new BenchResult(
                intOf(fields, "window", line),
                intOf(fields, "actors", line),
                intOf(fields, "messages", line),
                intOf(fields, "accepted", line),
                intOf(fields, "completed", line),
                intOf(fields, "rejected", line),
                booleanOf(fields, "incomplete", line),
                doubleOf(fields, "wallMs", line),
                doubleOf(fields, "throughput", line),
                longOf(fields, "serviceP50us", line),
                longOf(fields, "serviceP99us", line),
                longOf(fields, "queueP50ms", line),
                longOf(fields, "queueP99ms", line),
                longOf(fields, "e2eP50ms", line),
                longOf(fields, "e2eP99ms", line),
                longOf(fields, "e2eMaxMs", line),
                intOf(fields, "peakRunning", line),
                doubleOf(fields, "cpuMax", line),
                intOf(fields, "mailboxes", line),
                booleanOf(fields, "serviceTiming", line),
                stats
        );
    }

    /**
     * 结果行里必须出现的字段名（供用例与自检使用）。
     */
    public static List<String> requiredFields() {
        return REQUIRED_FIELDS;
    }

    /**
     * 表格表头。
     */
    public static String header() {
        return String.format(Locale.ROOT,
                "%-8s %7s %12s %10s %10s %11s %10s %10s %9s %8s",
                "window", "cpu%", "throughput", "svcP50us", "svcP99us", "queueP99ms", "e2eP50ms", "e2eP99ms", "peakRun", "rejected");
    }

    /**
     * 表格一行（服务时长不可用时显示 n/a）。
     */
    public String row() {
        String cpu = processCpuMaxPercent < 0.0d ? "    n/a" : String.format(Locale.ROOT, "%7.0f", processCpuMaxPercent);
        String svc50 = serviceTimingAvailable ? String.valueOf(serviceP50Us) : "n/a";
        String svc99 = serviceTimingAvailable ? String.valueOf(serviceP99Us) : "n/a";
        return String.format(Locale.ROOT,
                "%-8d %s %12.0f %10s %10s %11d %10d %10d %9d %8d",
                window, cpu, throughputPerSec, svc50, svc99, queueP99Ms, e2eP50Ms, e2eP99Ms, peakRunning, rejected);
    }

    /**
     * 多行摘要（单窗口模式用）。
     */
    public String summary() {
        StringBuilder sb = new StringBuilder();
        sb.append("窗口        : ").append(window).append(System.lineSeparator());
        sb.append("消息        : 提交 ").append(messages)
                .append(" / 受理 ").append(accepted)
                .append(" / 完成 ").append(completed)
                .append(" / 拒绝 ").append(rejected)
                .append(incomplete ? "   << 超时未跑完" : "")
                .append(System.lineSeparator());        sb.append("耗时        : ").append(fmt(wallMs)).append(" ms").append(System.lineSeparator());
        sb.append("吞吐        : ").append(fmt(throughputPerSec)).append(" msg/s").append(System.lineSeparator());
        if (serviceTimingAvailable) {
            sb.append("服务时长    : P50 ").append(serviceP50Us).append(" us / P99 ").append(serviceP99Us)
                    .append(" us   <- Little's Law 的输入").append(System.lineSeparator());
            sb.append("排队等待    : P50 ").append(queueP50Ms).append(" ms / P99 ").append(queueP99Ms)
                    .append(" ms   <- 窗口够不够的直接证据").append(System.lineSeparator());
        } else {
            sb.append("服务时长    : n/a（真实业务负载无法在业务 actor 内埋点）").append(System.lineSeparator());
            sb.append("排队等待    : n/a（已计入端到端）").append(System.lineSeparator());
        }
        sb.append("端到端延迟  : P50 ").append(e2eP50Ms).append(" ms / P99 ").append(e2eP99Ms)
                .append(" ms / max ").append(e2eMaxMs).append(" ms").append(System.lineSeparator());
        sb.append("在途峰值    : ").append(peakRunning).append("（窗口 ").append(window)
                .append("；采样自框架的 runningSlices，因此是下界）")
                .append(System.lineSeparator());
        if (profileMismatchSuspected()) {
            sb.append("!! 警告     : 有消息完成但在被测档位上没有任何邮箱（mailboxes=0）——")
                    .append("很可能压错了档位：真实业务模块自己声明档位，请把 --profile 设成它的档位")
                    .append("（例如 Sworn 模块是 SWORN）。")
                    .append(System.lineSeparator());
        }
        if (peakSampleTooCoarse()) {
            sb.append("注意        : 在途峰值采到 0 —— 负载跑得太快，没抓到峰值；")
                    .append("要看并发深度请加大 --messages（例如 10 万起）。")
                    .append(System.lineSeparator());
        }
        if (warmupDominated()) {
            sb.append("注意        : 本次只跑了 ").append(fmt(wallMs)).append(" ms（< ")
                    .append(MIN_STEADY_STATE_MILLIS)
                    .append(" ms）—— 测到的是 JIT 预热，不是稳态：")
                    .append("同一配置下把 --messages 放大到能跑 20~30 秒，吞吐会明显更高")
                    .append("（实测差 4.8 倍）。这份数字不能用来定额度/窗口。")
                    .append(System.lineSeparator());
        }
        sb.append("进程 CPU 峰值: ").append(processCpuMaxPercent < 0.0d
                        ? "n/a（样本不足，跑久一点可拿到）"
                        : fmt(processCpuMaxPercent) + " %")
                .append(System.lineSeparator());
        sb.append("邮箱数      : ").append(mailboxCount).append(System.lineSeparator());
        sb.append("runtime 快照: ").append(statsSummary).append(System.lineSeparator());
        return sb.toString();
    }

    /**
     * 服务时长中位数（毫秒）—— {@code calibrate} 用它换算窗口。
     * <p>
     * 用 P50 而不是均值：均值会被少数长耗时请求拉高，进而把窗口算大；
     * P50 代表"典型一条消息占窗口多久"，更贴近容量规划要的那个数。
     */
    public double serviceMedianMs() {
        return serviceP50Us / 1_000.0d;
    }

    /**
     * {@code stats} 里"被测模块额度快照"那一段（形如
     * {@code module=sworn_team, profile=SWORN, permit=16, source=override(<Module>), inFlight=13, peak=13, usage=81%, denied=0}）；
     * 没有该段时返回空串。
     * <p>
     * <b>为什么 {@code moduleGate} 必须把它打出来</b>：这个命令的全部目的就是"某个模块该配多少额度"，
     * 而判据里 {@code denied}（唯一"确定不够"的证据）与 {@code peak}（区间高水位）都不在
     * {@link #row()} 里 —— 只打吞吐与 {@code peakRunning} 的话，读的人只能靠"吞吐涨不动了"去猜，
     * 而那正是"平台期在窗口还是在下游"分不清的那个坑。{@code source} 同样必要：
     * 它区分 {@code permit=N} 是"特意配的"还是"没配过、继承 Common 默认值"。
     * <p>
     * 返回的是<b>展示字符串</b>（与报告里那一行同源），不是结构化数据：
     * 它只用于人读，判读规则见 {@code ModulePermitReporter} 的判据词典。
     */
    public String targetModulePermitSummary() {
        int at = statsSummary == null ? -1 : statsSummary.indexOf(TARGET_MODULE_MARKER);
        return at < 0 ? "" : statsSummary.substring(at + TARGET_MODULE_MARKER.length()).trim();
    }

    /**
     * 疑似压错了档位：有消息完成，但在被测档位上<b>一个邮箱都没有</b>。
     * <p>
     * 为什么这是个必须报警的错误：真实业务模块自己声明的档位（例如 Sworn 用 SWORN）与
     * 命令行 {@code --profile} 是两回事 —— {@code --profile} 只决定"临时配置里哪个档位拿显式窗口"。
     * 两者不一致时，窗口被配到了没人用的档位上，业务实际跑在自动推导的窗口下，
     * 测出来的数字与"你以为在测的窗口"无关。不报警的话这个错误完全静默。
     */
    public boolean profileMismatchSuspected() {
        return completed > 0 && mailboxCount == 0;
    }

    /**
     * 采样分辨率不足：负载跑得太快，峰值没被抓到（采样是有间隔的）。
     */
    public boolean peakSampleTooCoarse() {
        return completed > 0 && peakRunning == 0;
    }

    /**
     * 本次运行<b>太短，测到的是 JIT 预热而不是稳态</b>：墙钟时间低于 {@link #MIN_STEADY_STATE_MILLIS}。
     * <p>
     * <b>为什么必须报警（2026-09-21 实测踩到，代价是一整轮错误结论）</b>：
     * 同一个配置（`sworn_team`、窗口 512、额度不绑）跑两次，只是消息数不同：
     * <ul>
     *   <li>{@code --messages=200000}（约 0.55 秒）→ <b>361,284 msg/s</b>；</li>
     *   <li>{@code --messages=40000000}（约 23 秒）→ <b>1,740,840 msg/s</b>。</li>
     * </ul>
     * <b>差 4.8 倍</b>，全部来自 C2 编译还没完成。短跑的"平台期"根本不是硬件或框架的上限，
     * 而是"并发到了 16 就足够喂饱一个<b>冷</b> JVM"。照它定额度会把需求低估近 5 倍 ——
     * 而且现象是"数字很稳定、看起来像个平台期"，所以完全不像错误。
     * <p>
     * 阈值取 5 秒：这是"能明显看到预热影响"的量级。真正的稳态测量建议 ≥ 20~30 秒
     * （见模块 {@code copilot-instructions.md} §二·四·一）。
     */
    public static final long MIN_STEADY_STATE_MILLIS = 5_000L;

    /**
     * 是否疑似"只测到预热"。见 {@link #MIN_STEADY_STATE_MILLIS}。
     */
    public boolean warmupDominated() {
        return completed > 0 && wallMs < MIN_STEADY_STATE_MILLIS;
    }

    /**
     * 一次扫描的整体结论。
     */
    public record SweepConclusion(
            BenchResult peak,
            BenchResult recommended,
            boolean plateauReached,
            List<String> notes
    ) {
        /**
         * 是否拿到了可用结论。
         */
        public boolean hasPeak() {
            return peak != null;
        }
    }

    /**
     * 汇总一批结果：找峰值、判断平台期、给出推荐窗口与诊断。
     * <p>
     * 三条规则都是实测中被误读教训换来的，缺一条就会误导：
     * <ol>
     *   <li><b>平台期</b>：最大窗口吞吐仍比前一个大 5% 以上 → 结论改为"测试范围不够"，
     *       并说明此时的推荐窗口只是"已测范围内最小"，不代表够用；</li>
     *   <li><b>窗口未被压满</b>：{@code peakInFlight < window} → 被 actor 数限制，
     *       该窗口的吞吐数字偏低，不代表它的能力；</li>
     *   <li><b>CPU 饱和</b>：≥90% 才说"加窗口无用"；说"瓶颈不在 CPU"必须同时已到平台期，
     *       否则曲线还在上升时这句话是错的。</li>
     * </ol>
     */
    public static SweepConclusion conclude(List<BenchResult> results, int plateauPercent) {
        List<String> notes = new ArrayList<>();
        if (results.isEmpty()) {
            return new SweepConclusion(null, null, false, notes);
        }
        BenchResult peak = results.get(0);
        for (BenchResult result : results) {
            if (result.throughputPerSec() > peak.throughputPerSec()) {
                peak = result;
            }
        }
        boolean plateauReached = false;
        if (results.size() >= 2) {
            double last = results.get(results.size() - 1).throughputPerSec();
            double previous = results.get(results.size() - 2).throughputPerSec();
            plateauReached = previous > 0.0d && last <= previous * 1.05d;
        }
        double threshold = peak.throughputPerSec() * Math.max(1, plateauPercent) / 100.0d;
        BenchResult recommended = null;
        for (BenchResult result : results) {
            if (result.throughputPerSec() >= threshold) {
                recommended = result;
                break;
            }
        }

        if (!plateauReached) {
            int lastWindow = results.get(results.size() - 1).window();
            notes.add("吞吐随窗口仍在上升（最大 " + fmt(peak.throughputPerSec()) + " msg/s 出现在窗口 "
                    + lastWindow + "）：测试范围不够，请把 --windows 上限扩大（例如 " + (lastWindow * 2)
                    + "）再跑。此时任何\"推荐窗口\"都只是已测范围内最小的那个，不代表够用。");
        }
        for (BenchResult result : results) {
            if (result.actors() < result.window()) {
                notes.add("窗口 " + result.window() + " 大于 actor 数 " + result.actors()
                        + "：本次<b>结构上</b>就不可能把窗口压满（一个 actor 同时只能跑一个时间片），"
                        + "所以这个窗口的吞吐数字偏低、不代表它的能力。"
                        + "要验证大窗口请把 --actors 提到不低于目标窗口（例如 --actors=" + result.window() + "）。"
                        + "生产同理：同时活跃 actor 少于窗口时，窗口配多大都用不上。");
                break;
            }
        }
        for (BenchResult result : results) {
            if (result.actors() >= result.window() && result.peakRunning() < result.window()) {
                notes.add("窗口 " + result.window() + " 的在途峰值只采到 " + result.peakRunning()
                        + "（< 窗口）：采样是瞬时抽点，跑得快的负载抓不到峰值。"
                        + "若消息体极短（内存型操作），这属于真实情况 —— 该负载本身并发深度不足，"
                        + "此时吞吐瓶颈不是窗口（要看提交路径、下游 flush 等）。"
                        + "要测窗口容量本身，请用带 IO 等待的负载（--io=10）让消息真正阻塞。");
                break;
            }
        }
        if (peak.processCpuMaxPercent() >= 90.0d) {
            notes.add("CPU 已接近饱和（" + fmt(peak.processCpuMaxPercent())
                    + "%）：继续加大窗口不会提升吞吐，只会抬高 P99。要更高吞吐需降低 CPU 段或加核。");
        } else if (plateauReached && peak.processCpuMaxPercent() >= 0.0d && peak.processCpuMaxPercent() < 60.0d) {
            notes.add("吞吐已到平台而 CPU 占用不高（" + fmt(peak.processCpuMaxPercent())
                    + "%）：瓶颈不在 CPU，去看下游容量或模块额度（用 moduleGate 命令确认）。");
        }
        if (results.stream().anyMatch(r -> r.rejected() > 0)) {
            notes.add("出现背压拒绝（rejected > 0）：邮箱被打满，提交速率超过消费能力；"
                    + "正常水位下这个值应为 0。");
        }
        if (results.stream().anyMatch(BenchResult::incomplete)) {
            notes.add("有场景超时未跑完：报告中的吞吐是未完成值，仅供参考（可加大 --timeout）。");
        }
        for (BenchResult result : results) {
            if (result.profileMismatchSuspected()) {
                notes.add("疑似压错档位：窗口 " + result.window() + " 下有消息完成，但在被测档位上邮箱数为 0。"
                        + "真实业务模块自己声明档位（Sworn 是 SWORN），请把 --profile 设成它的档位，"
                        + "否则窗口被配到了没人用的档位上，测出来的数字与目标窗口无关。");
                break;
            }
        }
        if (results.stream().allMatch(BenchResult::peakSampleTooCoarse)) {
            notes.add("在途峰值始终采到 0：负载跑得太快（采样有间隔），并发深度没被抓到。"
                    + "要看并发请加大 --messages。");
        }
        if (notes.isEmpty()) {
            notes.add("未发现明显瓶颈信号。");
        }
        return new SweepConclusion(peak, recommended, plateauReached, notes);
    }

    /**
     * Little's Law：由目标吞吐与单条服务时长反推窗口。
     * <p>
     * <b>serviceMs 必须是服务时长</b>（消息体自身耗时），不是端到端延迟 ——
     * 用端到端算会把排队时间再算一遍，窗口被重复放大。
     *
     * @param targetQps     目标吞吐（条/秒）
     * @param serviceMs     单条消息服务时长（毫秒）
     * @param safetyPercent 安全余量百分比（&gt;= 0）
     */
    public static int calibrateWindow(int targetQps, double serviceMs, int safetyPercent) {
        if (targetQps <= 0) {
            throw new IllegalArgumentException("targetQps 必须 > 0，实际 " + targetQps);
        }
        if (serviceMs <= 0.0d) {
            throw new IllegalArgumentException("serviceMs 必须 > 0，实际 " + serviceMs);
        }
        double window = targetQps * (serviceMs / 1_000.0d) * (1.0d + Math.max(0, safetyPercent) / 100.0d);
        return Math.max(1, (int) Math.ceil(window));
    }

    /**
     * 按核数把窗口换算成配置里的 windowFactor（向上取整，宁可大一点）。
     */
    public static int windowFactorFor(int window, int cores) {
        return Math.max(1, (int) Math.ceil(window / (double) Math.max(1, cores)));
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.1f", value);
    }

    /**
     * 取一个必需字段；缺失或空白就报错（不是填 0）。
     */
    private static String required(Map<String, String> fields, String key, String line) {
        String value = fields.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("结果行缺少必需字段 " + key
                    + "（父子两端的格式契约破了：字段改名/条件输出/输出被截断？）: " + raw(line));
        }
        return value;
    }

    private static int intOf(Map<String, String> fields, String key, String line) {
        String value = required(fields, key, line);
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("结果行字段 " + key + " 不是整数: '"
                    + value + "' —— " + raw(line), e);
        }
    }

    private static long longOf(Map<String, String> fields, String key, String line) {
        String value = required(fields, key, line);
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("结果行字段 " + key + " 不是整数: '"
                    + value + "' —— " + raw(line), e);
        }
    }

    private static double doubleOf(Map<String, String> fields, String key, String line) {
        String value = required(fields, key, line);
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("结果行字段 " + key + " 不是数值: '"
                    + value + "' —— " + raw(line), e);
        }
    }

    /**
     * 布尔字段：{@code Boolean.parseBoolean} 会把任何非 "true" 的值静默当成 false，
     * 所以这里显式只接受 true/false。
     */
    private static boolean booleanOf(Map<String, String> fields, String key, String line) {
        String value = required(fields, key, line);
        if ("true".equalsIgnoreCase(value)) {
            return true;
        }
        if ("false".equalsIgnoreCase(value)) {
            return false;
        }
        throw new IllegalStateException("结果行字段 " + key + " 不是 true/false: '"
                + value + "' —— " + raw(line));
    }

    private static String raw(String line) {
        if (line == null) {
            return "(null)";
        }
        return line.length() > RAW_LINE_LIMIT ? line.substring(0, RAW_LINE_LIMIT) + "…" : line;
    }
}
