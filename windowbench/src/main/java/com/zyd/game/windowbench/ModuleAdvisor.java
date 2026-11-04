package com.zyd.game.windowbench;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * 由“逐额度实测”推出<b>每个模块该拿多少并发额度</b>，并给出可直接粘贴进
 * {@code actor_runtime.xml} 的 {@code <Module>} 片段。
 *
 * <h2>为什么需要它</h2>
 * 框架给了两道闸门（并发窗口、每模块额度），但“每个模块各拿多少”过去只能靠平均分：
 * {@code Common.moduleMaxConcurrentTasks} 是一个全局值，三个模块一律拿到同一个数。
 * 而模块之间的运行特征差别很大 —— 高频极短的消息要的是“额度”（同时有几条在跑），
 * 低频含 DB/RMI 往返的消息要的是“等待时间 × 频率”。用同一个数字配它们，
 * 结果必然是“有的模块在排队、有的模块在浪费额度”。
 *
 * <h2>建议是怎么算出来的（两条证据取较大者）</h2>
 * <ol>
 *   <li><b>实测拐点</b>：把额度从 1 一路加到不限制，看吞吐在哪个值上不再涨
 *       （{{@code >= 峰值 × 95%}} 的最小额度，与 {@link BenchResult#conclude} 同一口径）。
 *       它回答“再少给就不够了”。</li>
 *   <li><b>理论需求（Little's Law）</b>：{@code 额度 ≈ 目标到达率 λ × 单条服务时长 S × (1 + 安全余量)}。
 *       它回答“按线上流量算应该给多少" —— 实测拐点只覆盖”压测当时那个到达率“，
 *       而 λ 是可变的（活动、开服、峰值时段），所以要有这一路。</li>
 * </ol>
 * 取较大者是保守选择：只按理论值会漏掉“消息本身变慢导致的额度需求上涨”，
 * 只按实测会漏掉“到达率比你压的高”。
 *
 * <h2>它明确不做什么</h2>
 * <ul>
 *   <li><b>不猜 λ</b>：目标到达率必须由调用方给出（业务埋点/线上统计）。压测端编不出这个数，
 *       而编错的代价是“建议额度看起来很精确、其实前提是假的”；</li>
 *   <li><b>不自动改配置</b>：只输出建议与片段。改生产配置要留痕、要评审，不是工具该顺手做的事；</li>
 *   <li><b>不做多模块混压</b>：本类按“单模块独立实测”给建议，因此没有计入模块间的窗口挤占 ——
 *       这一点会在 {@link Report#notes()} 里明确写出来。</li>
 * </ul>
 */
public final class ModuleAdvisor {

    /**
     * 判定“吞吐不再上涨”的阈值（%峰值），与 {@link BenchResult#conclude} 的默认口径一致。
     */
    public static final int PLATEAU_PERCENT = 95;

    /**
     * {@code --modulePermit=0} 归一化后等效的额度：临时配置给被测模块接近整窗的额度，
     * 所以“不限制”实际就是整个窗口。
     */
    private static final String UNLIMITED_LABEL = "不限制";

    /**
     * 一次实测点。
     *
     * @param requestedPermit 命令行给的额度（0 = 不限制）
     * @param result          该额度下的测量结果
     */
    public record Point(int requestedPermit, BenchResult result) {
    }

    /**
     * 一个模块的输入：名字、目标到达率、以及它的额度扫描结果。
     */
    public record ModuleInput(String module, int targetQps, List<Point> points) {
    }

    /**
     * 单个模块的建议。
     *
     * @param module          模块名
     * @param targetQps       目标到达率（λ，消息/秒）
     * @param serviceMillis   实测单条服务时长 S（毫秒）—— Little's Law 的输入，也是"并发需求"的来源
     * @param theoreticalPermit 由 λ × S × (1+余量) 推出的额度
     * @param kneePermit      实测拐点额度（吞吐达到峰值 95% 的最小额度）
     * @param recommendedPermit 最终建议额度（= max(理论, 拐点)，并受单模块上限约束）
     * @param cappedByLimit   true 表示建议值被“单模块上限（窗口/分母）”截断
     * @param loadNature      负载性质：CPU 饱和 / 排队主导（IO 阻塞型）/ 服务时长主导
     * @param protection      该模块在窗口不够时的保障优先级（见 {@link #protectionOf}）
     * @param limitIsBottleneck true 表示实测显示“额度就是瓶颈”（加额度吞吐仍在涨）
     * @param rationale       依据（给报告与评审看的一句话）
     * @param warnings        该模块特有的提醒（可能为空）
     */
    public record Advice(String module, int targetQps, double serviceMillis, int theoreticalPermit,
                         int kneePermit, int recommendedPermit, boolean cappedByLimit, String loadNature,
                         String protection, boolean limitIsBottleneck, String rationale,
                         List<String> warnings) {

        /**
         * 该模块的<b>最低可用额度</b>：低于它一定会排队（实测拐点）。
         * <p>
         * 窗口不够时优先保住这个值 —— 它是"不排队"的实测下界，
         * 而 {@link #recommendedPermit()} 里还含有"为未来流量留的余量"，那部分可以先欠着。
         */
        public int minimumPermit() {
            return Math.max(1, Math.min(recommendedPermit(), kneePermit()));
        }

        /**
         * 该模块的<b>平均并发需求</b>：{@code λ × S}，即"平均同时有几条消息在途"。
         * <p>
         * 这是 Little's Law 里那个 L。它和 {@link #recommendedPermit()}（额度）是<b>两个不同的量</b>：
         * <ul>
         *   <li><b>并发需求</b>决定"窗口够不够"：所有模块的需求之和必须 ≤ 窗口，
         *       否则它们一定会互相挤占（总有人在等窗口许可）；</li>
         *   <li><b>额度</b>是单模块的并发上限：各模块额度之和可以大于窗口 ——
         *       那只是说"它们不能同时到各自的上限"，只要平均需求装得下就没问题。</li>
         * </ul>
         * 把这两个量混为一谈会导致两种相反的误判：要么为了"额度之和 ≤ 窗口"把额度配得过小，
         * 要么看到"额度之和 ≤ 窗口"就以为窗口够用。所以报告里两个都要给。
         * <p>
         * 取整向上：需求是"至少要有这么多并发位置"，向下取整会把不足当成够用。
         */
        public int concurrentDemand() {
            if (serviceMillis <= 0.0d) {
                return 0;
            }
            return (int) Math.ceil(targetQps * serviceMillis / 1_000.0d);
        }
    }

    /**
     * 窗口约束下的实际分配（"哪个模块拿多少"的最终答案）。
     *
     * @param module     模块名
     * @param need       按流量算出来的需求量（{@link Advice#recommendedPermit()}）
     * @param granted    在目标窗口内实际能给的额度
     * @param minimum    最低可用额度（低于它一定排队）
     * @param protection 保障优先级（窗口不够时按它决定谁先被削）
     */
    public record Allocation(String module, int need, int granted, int minimum, String protection) {
        /**
         * 是否被削过（拿到的少于需求）。
         */
        public boolean cut() {
            return granted < need;
        }

        /**
         * 是否被削到了"一定排队"的程度 —— 这是必须让看报告的人知道的那一类。
         */
        public boolean belowMinimum() {
            return granted < minimum;
        }
    }

    /**
     * 保障优先级：窗口不够时，先削谁。
     * <p>
     * 判据来自负载性质，而不是"哪个模块更重要"（那是业务判断，工具不该替人做）：
     * <ul>
     *   <li><b>优先保障</b>：排队主导（IO 阻塞型）—— 额度直接决定吞吐，削它等于直接掉容量；</li>
     *   <li><b>可压缩</b>：CPU 饱和 —— 它已经打满 CPU，再加额度只会抬高 P99，
     *       削到额度不影响吞吐（瓶颈不在额度）；或服务时长主导 —— 额度需求本来就小，
     *       削减的绝对值也小；</li>
     *   <li><b>常规</b>：其余情况。</li>
     * </ul>
     * 注意这只用于"窗口不够时的排序"，不改变各模块自身的需求量。
     */
    static String protectionOf(String loadNature) {
        if (loadNature.contains("排队主导")) {
            return "优先保障";
        }
        if (loadNature.contains("CPU 饱和") || loadNature.contains("服务时长主导")) {
            return "可压缩";
        }
        return "常规";
    }

    /**
     * 单模块额度上限 = <b>窗口本身</b>。
     * <p>
     * 为什么是窗口而不是"窗口 / 某个分母"：框架侧的额度约束现在是两条 ——
     * 单模块额度 {@code <= 窗口}（超过直接抛异常，不再静默收敛），
     * 以及同一档位 {@code Σ(额度) <= 窗口}（由 {@link Report#totalRecommendedPermit()}
     * 与窗口的比较表达）。所以单模块的上限就是窗口；而"能不能拿到整个窗口"
     * 取决于该档位是否只有它一个模块。
     * <p>
     * 旧口径 {@code 窗口 / moduleWindowDivisor} 已随框架一起删除（2026-09-21）。
     * <p>
     * 之所以抽成静态方法：{@link #adviseOne}（算每个模块的建议额度）与
     * {@link Report#perModuleLimit()}（生成全局提醒）都要用它。这两处以前各写一份
     * {@code Math.max(1, window)}，改一处不改另一处就会让"提醒说的上限"和"实际截断用的上限"
     * 不一致 —— 报告会自相矛盾，而且不会编译报错。上限只允许有一个定义。
     */
    static int perModuleLimitOf(int window) {
        return Math.max(1, window);
    }

    /**
     * 一次建议的完整结果（所有模块 + 窗口约束下的分配）。
     *
     * @param advices        每个模块一条（按输入顺序）
     * @param window         目标窗口
     * @param safetyPercent  安全余量
     * @param totalQps       所有模块的目标到达率之和
     * @param allocation     窗口约束下的实际分配（与 {@code advices} 同序）
     * @param notes          全局提醒（窗口够不够、谁被削、要不要提窗口等）
     */
    public record Report(List<Advice> advices, int window, int safetyPercent,
                         int totalQps, List<Allocation> allocation, List<String> notes) {

        /**
         * 所有模块<b>需求</b>额度之和（未受窗口约束）。
         * <p>
         * 它必须和窗口比：和超过窗口意味着这些模块在忙时只能互相等（表现是排队时间涨、
         * 吞吐不涨），此时要么提高窗口，要么接受 {@link #allocation()} 里的削减。
         */
        public int totalRecommendedPermit() {
            int sum = 0;
            for (Advice advice : advices) {
                sum += advice.recommendedPermit();
            }
            return sum;
        }

        /**
         * 分配后实际给出的额度之和（必然 ≤ 窗口，除非窗口连"不排队"都做不到）。
         */
        public int allocatedTotal() {
            int sum = 0;
            for (Allocation entry : allocation) {
                sum += entry.granted();
            }
            return sum;
        }

        /**
         * 所有模块的<b>平均并发需求之和</b>（Σ λᵢ × Sᵢ）。
         * <p>
         * 这是判断"窗口够不够这几个模块一起跑"的<b>正确指标</b>：
         * 它必须 ≤ 窗口，否则一定有人排队（总有人在等窗口许可）。
         * 而"额度之和 ≤ 窗口"是<b>另一回事</b> —— 额度是各模块的并发上限，
         * 上限之和大于窗口只说明"它们不能同时到各自的上限"，只要平均需求装得下就没问题。
         */
        public int totalConcurrentDemand() {
            int sum = 0;
            for (Advice advice : advices) {
                sum += advice.concurrentDemand();
            }
            return sum;
        }

        /**
         * 窗口相对"平均并发需求"的余量：正数表示够用（还有这么多并发位置空闲）。
         * <p>
         * 这个余量是给"突发"用的：需求是按平均算的，短时峰值会高于它。
         * 余量太薄（例如 &lt; 20%）时，突发流量会立刻表现为排队 —— 但那是"余量不足"，
         * 与"窗口装不下"是两回事，报告里分开说。
         */
        public int windowHeadroom() {
            return window - totalConcurrentDemand();
        }

        /**
         * 按当前各模块的 S，反推"这个窗口最多能承受多高的总到达率"（消息/秒）。
         * <p>
         * 口径：{@code 窗口 / Σ(λᵢ/总λ × Sᵢ)}，也就是用"加权平均服务时长"去除窗口。
         * 用途：当 λ 要涨时，直接看这个数就知道还有多少空间 ——
         * 比反复跑扫描快得多（前提是 S 没变，而 S 是实测出来的）。
         */
        public int sustainableTotalQps() {
            if (totalQps <= 0) {
                return 0;
            }
            double weightedServiceMs = 0.0d;
            for (Advice advice : advices) {
                weightedServiceMs += advice.serviceMillis() * (advice.targetQps() * 1.0d / totalQps);
            }
            if (weightedServiceMs <= 0.0d) {
                return 0;
            }
            return (int) Math.floor(window / (weightedServiceMs / 1_000.0d));
        }

        /**
         * 是否所有模块都拿到了需求量（窗口够用）。
         */
        public boolean allocationFitsWindow() {
            return allocation.stream().noneMatch(Allocation::cut);
        }

        /**
         * 单模块额度上限 = <b>窗口本身</b>。
         * <p>
         * 为什么是窗口而不是"窗口 / 某个分母"：框架侧的额度约束现在是两条 ——
         * 单模块额度 {@code <= 窗口}（超过直接抛异常，不再静默收敛），
         * 以及同一档位 {@code Σ(额度) <= 窗口}（后者由 {@link #totalRecommendedPermit()}
         * 与窗口的比较表达）。所以单模块的上限就是窗口；而"能不能拿到整个窗口"
         * 取决于该档位是否只有它一个模块。
         * <p>
         * 旧口径 {@code 窗口 / moduleWindowDivisor} 已随框架一起删除（2026-09-21）。
         */
        public int perModuleLimit() {
            return perModuleLimitOf(window);
        }

        /**
         * 换成"按核数推导"的 windowFactor 需要多少（把 {@link #totalRecommendedPermit()} 装进窗口）。
         * <p>
         * 直接用建议额度之和而不是窗口本身：窗口可以显式写在档位节点上（绕过推导），
         * 所以这里给的是"如果你想走自动推导，倍数至少要多少"。
         */
        public int windowFactorFor(int cores) {
            return BenchResult.windowFactorFor(totalRecommendedPermit(), cores);
        }

        /**
         * 取某个模块的分配结果（找不到返回 null）。
         */
        public Allocation allocationOf(String module) {
            for (Allocation entry : allocation) {
                if (entry.module().equals(module)) {
                    return entry;
                }
            }
            return null;
        }

        /**
         * 可直接粘贴进 {@code actor_runtime.xml} 的 {@code <Module>} 片段。
         * <p>
         * 写的是<b>分配后</b>的额度（不是需求量）：配置要能直接生效，而不是"贴上去之后还得自己算"。
         * 被削减的模块会在注释里写明原因，避免以后有人看到数字比建议表小就以为是笔误。
         */
        public String xmlSnippet() {
            StringBuilder sb = new StringBuilder();
            sb.append("<!-- 由 windowbench advise 生成：目标总速率 ").append(totalQps)
                    .append(" 消息/秒，安全余量 ").append(safetyPercent).append("%；")
                    .append("需求额度之和 ").append(totalRecommendedPermit())
                    .append("，窗口 ").append(window)
                    .append("（单模块上限 ").append(perModuleLimit()).append("） -->\n");
            if (!allocationFitsWindow()) {
                sb.append("<!-- 注意：窗口装不下全部需求，下面写的是【削减后】的额度；")
                        .append("被削到最低可用额度以下的模块会排队（见报告里的分配表） -->\n");
            }
            for (Advice advice : advices()) {
                Allocation entry = allocationOf(advice.module());
                int granted = entry == null ? advice.recommendedPermit() : entry.granted();
                sb.append("<Module name=\"").append(advice.module())
                        .append("\" maxConcurrentTasks=\"").append(granted).append("\"/>")
                        .append("    <!-- λ=").append(advice.targetQps()).append("，")
                        .append(advice.loadNature()).append("，").append(advice.protection());
                if (entry != null && entry.cut()) {
                    sb.append("；需求 ").append(entry.need()).append(" 被削到 ").append(granted);
                }
                sb.append(" -->\n");
            }
            return sb.toString();
        }

        /**
         * 控制台/留底用的建议表（列宽按内容对齐）：需求、分配、并发需求并排，削减一眼可见。
         */
        public String toTable() {
            List<String[]> rows = new ArrayList<>();
            rows.add(new String[]{"模块", "目标QPS", "服务时长ms", "并发需求", "理论额度", "实测拐点",
                    "需求额度", "分配额度", "保障", "负载性质"});
            for (Advice advice : advices()) {
                Allocation entry = allocationOf(advice.module());
                String granted = entry == null ? String.valueOf(advice.recommendedPermit())
                        : String.valueOf(entry.granted());
                if (entry != null && entry.belowMinimum()) {
                    granted = granted + "(会排队)";
                } else if (entry != null && entry.cut()) {
                    granted = granted + "(已削)";
                }
                rows.add(new String[]{
                        advice.module(),
                        String.valueOf(advice.targetQps()),
                        fmt(advice.serviceMillis()),
                        String.valueOf(advice.concurrentDemand()),
                        String.valueOf(advice.theoreticalPermit()),
                        advice.kneePermit() > 0 ? String.valueOf(advice.kneePermit()) : UNLIMITED_LABEL,
                        String.valueOf(advice.recommendedPermit()) + (advice.cappedByLimit() ? "(截断)" : ""),
                        granted,
                        advice.protection(),
                        advice.loadNature()});
            }
            int[] widths = new int[10];
            for (String[] row : rows) {
                for (int i = 0; i < row.length; i++) {
                    widths[i] = Math.max(widths[i], displayWidth(row[i]));
                }
            }
            StringBuilder sb = new StringBuilder();
            for (String[] row : rows) {
                for (int i = 0; i < row.length; i++) {
                    sb.append(pad(row[i], widths[i]));
                    if (i < row.length - 1) {
                        sb.append("  ");
                    }
                }
                sb.append('\n');
            }
            return sb.toString();
        }
    }

    private ModuleAdvisor() {
    }

    /**
     * 对一个模块的扫描结果给出建议。
     *
     * @param window        目标窗口（用于把“不限制”归一化成实际生效额度，以及算单模块上限）
     */
    public static Report advise(int window, int safetyPercent,
                                List<ModuleInput> inputs) {
        List<Advice> advices = new ArrayList<>(inputs.size());
        int totalQps = 0;
        for (ModuleInput input : inputs) {
            totalQps += input.targetQps();
            advices.add(adviseOne(input, window, safetyPercent));
        }
        List<Allocation> allocation = allocate(window, advices);
        Report report = new Report(List.copyOf(advices), window, safetyPercent, totalQps,
                allocation, List.of());
        List<String> notes = buildNotes(report);
        return new Report(List.copyOf(advices), window, safetyPercent, totalQps,
                allocation, List.copyOf(notes));
    }

    /**
     * 生成全局提醒。
     * <p>
     * 顺序是有意的：<b>先讲"窗口够不够"（并发需求），再讲"额度怎么分"</b>。
     * 这两件事必须分开说 —— 混在一起会让人以为"额度之和 ≤ 窗口"就等于窗口够用。
     */
    private static List<String> buildNotes(Report report) {
        List<String> notes = new ArrayList<>();
        int window = report.window();
        List<Advice> advices = report.advices();
        int perModuleLimit = report.perModuleLimit();
        int needSum = report.totalRecommendedPermit();
        int demand = report.totalConcurrentDemand();
        int headroom = report.windowHeadroom();

        // ① 窗口容量（真正的"够不够"判据）。
        if (demand > window) {
            notes.add("【窗口容量】这些模块的平均并发需求合计 " + demand + " 超过窗口 " + window
                    + "（口径：Σ λᵢ × Sᵢ，即平均同时有几条消息在途）："
                    + "窗口装不下，它们一定会互相挤占（总有人在等窗口许可）。"
                    + "两条出路：把窗口提到 " + demand + " 以上（自动推导时 windowFactor 至少 "
                    + BenchResult.windowFactorFor(demand, Runtime.getRuntime().availableProcessors())
                    + "，按本机 " + Runtime.getRuntime().availableProcessors() + " 核算），"
                    + "或把总到达率降到约 " + report.sustainableTotalQps() + " 消息/秒以下"
                    + "（按当前加权平均服务时长算）。");
        } else if (demand > 0) {
            String extra = headroom * 100.0d / window < 20.0d
                    ? "（余量不足 20%，突发流量会立刻表现为排队；注意需求是按平均算的，峰值会更高）"
                    : "（余量 " + fmt(headroom * 100.0d / window) + "%，够吸收一般突发）";
            notes.add("【窗口容量】平均并发需求合计 " + demand + " ≤ 窗口 " + window + "，余量 "
                    + headroom + " 个并发位置" + extra
                    + "。按当前加权平均服务时长，这个窗口最多能承受约 "
                    + report.sustainableTotalQps() + " 消息/秒。");
        }

        // ② 额度分配（与窗口容量是两件事，必须分开说）。
        if (needSum > window) {
            notes.add("【额度分配】需求额度之和 " + needSum + " 超过窗口 " + window
                    + "（额度是各模块的并发上限，之和大于窗口只说明它们不能同时到各自的上限）——"
                    + "下面给的是【削减后】的分配（合计 " + report.allocatedTotal() + "）。"
                    + "若要不削减：窗口至少 " + needSum + "（windowFactor ≥ "
                    + report.windowFactorFor(Runtime.getRuntime().availableProcessors()) + "）。");
        } else if (needSum < window / 2) {
            notes.add("【额度分配】需求额度之和 " + needSum + " 远小于窗口 " + window + "："
                    + "说明单模块额度（不是窗口）才是当前的限制项；"
                    + "也可以考虑下调 windowFactor 省内存（窗口本身是“可同时执行的邮箱数”上限）。");
        }
        for (Advice advice : advices) {
            if (advice.recommendedPermit() >= perModuleLimit) {
                notes.add("【额度分配】模块 " + advice.module() + " 的需求额度 " + advice.recommendedPermit()
                        + " 已达到单模块上限 " + perModuleLimit + "（= 窗口本身）："
                        + "单模块不可能拿到超过窗口的并发位置，要再涨只能提高窗口。"
                        + "注意：如果该档位还有别的模块，它们的额度之和必须 <= 窗口，"
                        + "所以这个模块实际能拿到的往往比窗口小。");
            }
            // 单模块上限装不下该模块的并发需求：这是独立于窗口的第三个约束，必须单独说。
            if (advice.concurrentDemand() > perModuleLimit) {
                notes.add("【单模块上限】模块 " + advice.module() + " 的平均并发需求 "
                        + advice.concurrentDemand() + " 超过单模块上限 " + perModuleLimit
                        + "（= 窗口本身）：给满额度它也会排队，且与窗口余量无关 —— 只能提高窗口。");
            }
        }
        appendAllocationNotes(notes, report.allocation(), window);
        if (advices.size() > 1) {
            notes.add("以上【窗口容量】是按各模块实测 S 算的（Little's Law），"
                    + "没有实测过它们同时跑时的互相挤占 —— 挤占一旦发生，实际 S 会因为 CPU/下游争用而变大，"
                    + "所以余量不要吃干净。");
        }
        notes.add("目标到达率 λ 必须来自业务埋点/线上统计；λ 错了需求与额度都跟着错"
                + "（本工具不猜 λ，也不自动改配置）。");
        return notes;
    }

    /**
     * 在目标窗口内做分配：<b>按保障优先级满足"最低可用额度"，余量按需求比例分</b>。
     * <p>
     * 为什么是这两步而不是简单按比例缩：
     * <ol>
     *   <li>每个模块都有一个"低于它一定排队"的实测下界（拐点）。按比例缩很容易把某个模块
     *       压到下界以下 —— 那是"直接掉容量"，与"少留一点未来余量"完全不是一回事，
     *       必须优先避免；</li>
     *   <li>保底之后剩下的额度才是"未来的余量"，按需求比例分是公平且可解释的
     *       （谁的需求大谁分到的绝对值多）。</li>
     * </ol>
     * <p>
     * <b>窗口连保底都装不下时，按 {@link Advice#protection()} 依次满足</b>：
     * 优先保障（排队主导，额度直接决定吞吐）→ 常规 → 可压缩（CPU 饱和 / 服务时长主导）。
     * 这一条是有依据的取舍，不是"谁更重要"：被放到后面的模块，额度对它的吞吐影响最小，
     * 所以"让它先排队"的代价最低。同一优先级内按保底比例分（组内没有"谁更该排队"的依据）。
     * 排到额度用尽之后的模块只能拿 1（最小可运行值）并被标成"会排队" ——
     * 这正是"窗口必须提高"的硬结论，不该被任何分配掩盖。
     *
     * @return 与 {@code advices} 同序的分配结果
     */
    static List<Allocation> allocate(int window, List<Advice> advices) {
        int floorTotal = 0;
        int needTotal = 0;
        for (Advice advice : advices) {
            floorTotal += advice.minimumPermit();
            needTotal += advice.recommendedPermit();
        }
        if (floorTotal > window) {
            return allocateByPriority(window, advices);
        }
        // 先保底。
        int[] granted = new int[advices.size()];
        int spare = window - floorTotal;
        for (int i = 0; i < advices.size(); i++) {
            granted[i] = advices.get(i).minimumPermit();
        }
        // 余量按"超出最低额度的需求"比例分（余量为 0 时直接保底）。
        int extraDemand = Math.max(0, needTotal - floorTotal);
        if (spare > 0 && extraDemand > 0) {
            int distributed = 0;
            for (int i = 0; i < advices.size(); i++) {
                int want = advices.get(i).recommendedPermit() - granted[i];
                if (want <= 0) {
                    continue;
                }
                int share = (int) Math.floor(spare * (want * 1.0d / extraDemand));
                share = Math.min(share, want);
                granted[i] += share;
                distributed += share;
            }
            // 取整会剩几个名额：按需求从大到小补，直到补完或没人还要。
            int leftover = spare - distributed;
            while (leftover > 0) {
                int best = -1;
                for (int i = 0; i < advices.size(); i++) {
                    int want = advices.get(i).recommendedPermit() - granted[i];
                    if (want > 0 && (best < 0 || want > advices.get(best).recommendedPermit() - granted[best])) {
                        best = i;
                    }
                }
                if (best < 0) {
                    break;
                }
                granted[best]++;
                leftover--;
            }
        }
        List<Allocation> result = new ArrayList<>(advices.size());
        for (int i = 0; i < advices.size(); i++) {
            result.add(new Allocation(advices.get(i).module(), advices.get(i).recommendedPermit(),
                    granted[i], advices.get(i).minimumPermit(), advices.get(i).protection()));
        }
        return List.copyOf(result);
    }

    /**
     * 窗口装不下全部保底额度时：按保障优先级依次满足。
     * <p>
     * 优先级顺序：优先保障 → 常规 → 可压缩。额度用尽之后剩下的模块拿 1（最小可运行值），
     * 由调用方把它们标成"会排队"。
     */
    private static List<Allocation> allocateByPriority(int window, List<Advice> advices) {
        int[] granted = new int[advices.size()];
        int remaining = window;
        // 按优先级分组（保持组内原有顺序，让输出与输入顺序一致，便于对照清单）。
        for (int rank = 0; rank <= 2; rank++) {
            List<Integer> group = new ArrayList<>();
            for (int i = 0; i < advices.size(); i++) {
                if (protectionRank(advices.get(i).protection()) == rank) {
                    group.add(i);
                }
            }
            if (group.isEmpty()) {
                continue;
            }
            int groupFloor = 0;
            for (int index : group) {
                groupFloor += advices.get(index).minimumPermit();
            }
            if (remaining >= groupFloor) {
                for (int index : group) {
                    granted[index] = advices.get(index).minimumPermit();
                }
                remaining -= groupFloor;
            } else {
                // 这一组就得排队：组内按保底比例分（组内没有"谁更该排队"的依据）。
                for (int index : group) {
                    int floor = advices.get(index).minimumPermit();
                    granted[index] = Math.max(1, (int) Math.floor(floor * (remaining * 1.0d / groupFloor)));
                }
                remaining = 0;
            }
        }
        List<Allocation> result = new ArrayList<>(advices.size());
        for (int i = 0; i < advices.size(); i++) {
            int minimum = advices.get(i).minimumPermit();
            int value = granted[i] > 0 ? granted[i] : 1;
            result.add(new Allocation(advices.get(i).module(), advices.get(i).recommendedPermit(),
                    Math.min(value, advices.get(i).recommendedPermit()), minimum, advices.get(i).protection()));
        }
        return List.copyOf(result);
    }

    /**
     * 保障优先级的排序权重：小的先被满足。
     */
    private static int protectionRank(String protection) {
        if ("优先保障".equals(protection)) {
            return 0;
        }
        if ("可压缩".equals(protection)) {
            return 2;
        }
        return 1;
    }

    /**
     * 把"谁被削、削到什么程度"写进全局提醒 —— 这是分配结果里最该被看见的部分。
     */
    private static void appendAllocationNotes(List<String> notes, List<Allocation> allocation, int window) {
        List<String> queuing = new ArrayList<>();
        List<String> trimmed = new ArrayList<>();
        for (Allocation entry : allocation) {
            if (entry.belowMinimum()) {
                queuing.add(entry.module() + "（拿到 " + entry.granted()
                        + "，低于最低可用 " + entry.minimum() + "）");
            } else if (entry.cut()) {
                trimmed.add(entry.module() + "（需求 " + entry.need() + " → " + entry.granted() + "）");
            }
        }
        if (!queuing.isEmpty()) {
            notes.add("这些模块会被削到【一定排队】的程度：" + String.join("、", queuing)
                    + "。这不是“少留余量”，而是直接掉容量 —— 要么提高窗口，要么降低它们的 λ，"
                    + "不要指望“跑起来看看”（排队一旦发生，吞吐与尾延迟会同时劣化）。");
        }
        if (!trimmed.isEmpty()) {
            notes.add("这些模块只被削掉了余量（仍在最低可用额度之上，不会排队）："
                    + String.join("、", trimmed) + "。流量涨到超过余量时它们会开始排队，"
                    + "届时应提高窗口而不是继续削。");
        }
        if (queuing.isEmpty() && trimmed.isEmpty()) {
            notes.add("分配结果：所有模块都拿到了按流量算出的需求额度（合计 ≤ 窗口 " + window + "），无需削减。");
        }
    }

    private static Advice adviseOne(ModuleInput input, int window, int safetyPercent) {
        List<String> warnings = new ArrayList<>();
        if (input.points().isEmpty()) {
            throw new IllegalArgumentException("模块 " + input.module() + " 没有任何实测点，无法给建议");
        }
        // 排序后统一按“实际生效额度”看曲线：requested=0（不限制）等价于整个窗口（测试配置 divisor=1）。
        List<Point> points = new ArrayList<>(input.points());
        points.sort(Comparator.comparingInt(point -> effectivePermit(point.requestedPermit(), window)));

        BenchResult peak = points.get(0).result();
        for (Point point : points) {
            if (point.result().throughputPerSec() > peak.throughputPerSec()) {
                peak = point.result();
            }
        }
        double threshold = peak.throughputPerSec() * PLATEAU_PERCENT / 100.0d;
        int knee = 0;
        for (Point point : points) {
            int effective = effectivePermit(point.requestedPermit(), window);
            if (point.result().throughputPerSec() >= threshold) {
                knee = effective;
                break;
            }
        }
        boolean limitIsBottleneck = knee > 0 && knee < window;
        // 达到 95% 峰值所需额度若接近窗口，说明额度/窗口本身可能就是限制项。
        if (knee >= window) {
            warnings.add("实测在窗口上限（" + window + "）才达到峰值吞吐：这说明限制项已经接近"
                    + "窗口本身，建议同时做一次窗口扫描（sweep）确认窗口是否也该调大。");
        }

        BenchResult widest = points.get(points.size() - 1).result();
        // 注意单位：serviceSecondsOf 返回【秒】（Little's Law 里 λ 的单位是"每秒"），
        // 而 Advice.serviceMillis 是【毫秒】。这个变量以前叫 serviceMs 却装的是秒，
        // 加"并发需求"时就踩到了（需求算出来小 1000 倍），所以改成显式命名。
        double serviceSeconds = serviceSecondsOf(widest, warnings);
        int theoretical = theoreticalPermit(input.targetQps(), serviceSeconds, safetyPercent);
        if (theoretical == 0) {
            warnings.add("拿不到 S，理论额度按 0 处理：建议额度只由实测拐点决定，"
                    + "线上到达率变化时这个值不会跟着调整。");
        }

        // 单模块上限 = 窗口本身（2026-09-21）：框架已删除 moduleWindowDivisor，
        // 额度约束变成"单模块 <= 窗口"（超过直接失败）+ "同档位 Σ <= 窗口"（由 totalRecommendedPermit 表达）。
        int perModuleLimit = perModuleLimitOf(window);
        int desired = Math.max(theoretical, knee);
        boolean capped = desired > perModuleLimit;
        int recommended = Math.min(desired, perModuleLimit);

        // 第三个约束（独立于窗口）：单模块额度上限本身可能装不下这个模块的平均并发需求。
        // 这时"给满额度也会排队"，而且与窗口大小无关 —— 必须单独报，否则看的人会以为
        // "额度已经给到上限了，那就是窗口的问题"，从而去调一个调不动的东西。
        int demand = (int) Math.ceil(input.targetQps() * serviceSeconds);
        if (demand > perModuleLimit) {
            warnings.add("平均并发需求 " + demand + " 已经超过单模块额度上限 " + perModuleLimit
                    + "（= 窗口本身）：即使把额度给满，这个模块也会排队 —— 只能提高窗口。");
        }

        String nature = loadNature(points, widest, serviceSeconds);
        StringBuilder rationale = new StringBuilder();
        rationale.append("λ=").append(input.targetQps()).append(" 消息/秒 × S=")
                .append(fmt(serviceSeconds * 1_000.0d)).append(" ms × (1+").append(safetyPercent).append("%) = ")
                .append(theoretical).append("；实测拐点 ").append(knee > 0 ? String.valueOf(knee) : UNLIMITED_LABEL)
                .append("（吞吐达峰值 ").append(PLATEAU_PERCENT).append("% 的最小额度）；取较大者");
        if (capped) {
            rationale.append("，但被单模块上限 ").append(perModuleLimit).append(" 截断");
        }
        rationale.append("。");

        if (widest.rejected() > 0) {
            warnings.add("最大额度档位出现背压拒绝 " + widest.rejected()
                    + " 次：那一档的吞吐是被拒的量，不是能力上限（额度给够时它应当为 0）。");
        }
        return new Advice(input.module(), input.targetQps(), serviceSeconds * 1_000.0d, theoretical, knee,
                recommended, capped, nature, protectionOf(nature), limitIsBottleneck, rationale.toString(),
                List.copyOf(warnings));
    }

    /**
     * 单条消息的服务时长（秒）—— Little's Law 里的 S。
     * <p>
     * 优先用框架给出的服务时长（只有内置模拟负载有）；真实业务负载拿不到，
     * 只能退化为“最大额度档位的端到端 P50"（此时排队最小）。这种退化必须写进提醒里：
     * 它<b>偏大</b>（把残余排队算进了服务时长），会推出偏大的额度 —— 宁可让人知道这一点，
     * 也不要给一个看起来精确的数字。
     */
    private static double serviceSecondsOf(BenchResult widest, List<String> warnings) {
        if (widest.serviceTimingAvailable() && widest.serviceP50Us() > 0L) {
            return widest.serviceP50Us() / 1_000_000.0d;
        }
        double e2e = widest.e2eP50Ms() / 1_000.0d;
        if (e2e <= 0.0d) {
            warnings.add("拿不到服务时长（既无框架服务时长、端到端 P50 也为 0）：建议额度只能按实测拐点给。");
            return 0.0d;
        }
        // 残余排队占比：queueP99 只是分位，用“端到端 P50 明显大于服务时长”的代理无法算，
        // 这里以“不限制档位仍有拒绝/端到端 P99 远大于 P50”作为排队未消的证据。
        double tailRatio = widest.e2eP50Ms() > 0 ? widest.e2eP99Ms() * 1.0d / widest.e2eP50Ms() : 1.0d;
        if (tailRatio > 2.0d) {
            warnings.add("S 取自“不限制档位的端到端 P50”，而该档位尾延迟是 P50 的 "
                    + fmt(tailRatio) + " 倍：队列很可能还没排空，S 偏大 → 建议额度偏保守。"
                    + "有业务埋点时请用埋点服务时长重算。");
        } else {
            warnings.add("S 取自“不限制档位的端到端 P50”（真实业务负载拿不到框架服务时长）；"
                    + "它含残余排队，比真实服务时长偏大，因此建议额度偏保守。");
        }
        return e2e;
    }

    /**
     * 负载性质：决定“加额度有没有用”。
     * <p>
     * 判据（顺序即优先级）：
     * <ol>
     *   <li>CPU 峰值 ≥ 90% → <b>CPU 饱和</b>：加额度只会把 P99 抬起来，要先降 CPU 或提并行度；</li>
     *   <li>最大额度档位的端到端 P50 明显大于服务时长（&gt;1.3 倍）→ <b>排队主导</b>：
     *       IO 阻塞型，加额度有效；</li>
     *   <li>否则 <b>服务时长主导</b>：消息短或 CPU 型，额度不是主要矛盾。</li>
     * </ol>
     */
    private static String loadNature(List<Point> points, BenchResult widest, double serviceSeconds) {
        double maxCpu = 0.0d;
        for (Point point : points) {
            maxCpu = Math.max(maxCpu, point.result().processCpuMaxPercent());
        }
        if (maxCpu >= 90.0d) {
            return "CPU 饱和（峰值 " + fmt(maxCpu) + "%）";
        }
        double serviceMs = serviceSeconds * 1_000.0d;
        if (serviceMs > 0.0d && widest.e2eP50Ms() > serviceMs * 1.3d) {
            return "排队主导（IO 阻塞型）";
        }
        return "服务时长主导";
    }
    /**
     * 理论额度：{@code ceil(λ × S × (1 + 余量))}，与 {@link BenchResult#calibrateWindow} 同一口径
     * （同一条 Little's Law、同一个向上取整，避免“标定”与“建议”给出两个数）。
     *
     * @return 理论额度；拿不到服务时长（{@code S <= 0}）时返回 0，表示“只能按实测拐点给"
     */
    static int theoreticalPermit(int targetQps, double serviceSeconds, int safetyPercent) {
        if (serviceSeconds <= 0.0d) {
            return 0;
        }
        return BenchResult.calibrateWindow(targetQps, serviceSeconds * 1_000.0d, safetyPercent);
    }

    private static int effectivePermit(int requestedPermit, int window) {
        return requestedPermit > 0 ? requestedPermit : window;
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private static int displayWidth(String text) {
        int width = 0;
        for (int i = 0; i < text.length(); i++) {
            width += text.charAt(i) > 0x2E80 ? 2 : 1;
        }
        return width;
    }

    private static String pad(String text, int width) {
        StringBuilder sb = new StringBuilder(text);
        int padding = width - displayWidth(text);
        for (int i = 0; i < padding; i++) {
            sb.append(' ');
        }
        return sb.toString();
    }
}
