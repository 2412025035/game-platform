package com.zyd.game.windowbench.fleet;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 一轮压测的结果。
 * <p>
 * 它同时是"给人看的报告"和"给下一轮算的输入"：既渲染成人可读的文本（{@link #render()}），
 * 也能一行一行写进历史表（{@link #historyLine()}），便于跨轮次对比
 * "玩家数增长时吞吐/延迟怎么变"。
 *
 * <h2>承载量怎么从这些数字里读出来</h2>
 * 关键不是"吞吐最大是多少"，而是"<b>在什么玩家数下延迟开始非线性上升、失败开始出现</b>"。
 * 所以每一轮都必须把下面三组一起看：
 * <ul>
 *   <li><b>卖出去的量</b>：吞吐、登录成功数；</li>
 *   <li><b>代价</b>：p50 / p95 / p99 延迟、平均延迟；</li>
 *   <li><b>代价的来源</b>：超时 / 断连 / 业务拒绝 各多少次，重连多少次。</li>
 * </ul>
 * 只有吞吐上升而延迟和失败都在涨，那说明已经过了拐点 —— 这时候的"吞吐"是排队排出来的。
 */
public final class FleetRun {

    private final FleetConfig config;
    private final PlayerScript script;
    private final FleetMetrics metrics;
    private final Duration elapsed;
    /**
     * 爬坡段时长（= 配置的 {@code rampUp}）。
     */
    private final Duration rampUpElapsed;
    /**
     * 稳态段时长（稳态窗口起点 → 收尾）。吞吐/延迟的口径都挂在这上面。
     */
    private final Duration steadyElapsed;
    /** 稳态窗口开始时已经上线的玩家数。 */
    private final int connectedAtSteadyStart;
    private final FleetMetrics.Segment rampUpSegment;
    private final FleetMetrics.Segment steadySegment;
    private final int playersRequested;
    private final int peakConnectedPlayers;
    private final int playersNotFinished;
    private final boolean allThreadsFinished;
    /**
     * 会合点状态<b>快照</b>：构造 {@code FleetRun} 时取一次，之后不再回查脚本。
     *
     * <h2>为什么必须快照（不是"顺手优化"）</h2>
     * 会合点的计数活在脚本对象里，而 {@code --sweep} 的多个档位<b>共用同一份编排对象</b>
     * （{@code PlayerFleet} 只按名字取脚本），每档开跑时会 {@code resetCounters()}。
     * 如果这里在渲染时才回查，那么：
     * <ul>
     *   <li>第一档的 {@link #rendezvousWaitedOut()} 会被第二档的重置抹成 false ——
     *       于是"第一档配对失败"这个前提问题<b>静默消失</b>，
     *       而 {@code CapacityReport} 正是在全部档位跑完之后才用这些对象下结论的；</li>
     *   <li>第一档的报告会显示第二档的发布数 —— 数字与它自己那一轮无关。</li>
     * </ul>
     * 两者都属于"报告与事实不一致"，比数字缺失危险得多。
     * 同一口径的另一个先例是稳态窗口终点（{@code windowEndedAt} 必须在收尾等待<b>之后立刻</b>取）。
     */
    private final java.util.List<RendezvousStat> rendezvous;

    FleetRun(FleetConfig config, PlayerScript script, FleetMetrics metrics, Duration elapsed,
             Duration rampUpElapsed, Duration steadyElapsed, FleetMetrics.Counters rampUpEnd,
             int connectedAtSteadyStart, int playersRequested, int peakConnectedPlayers,
             int playersNotFinished, boolean allThreadsFinished) {
        this.config = config;
        this.script = script;
        this.metrics = metrics;
        this.elapsed = elapsed;
        this.rampUpElapsed = rampUpElapsed;
        this.steadyElapsed = steadyElapsed;
        this.connectedAtSteadyStart = connectedAtSteadyStart;
        this.playersRequested = playersRequested;
        this.peakConnectedPlayers = peakConnectedPlayers;
        this.playersNotFinished = playersNotFinished;
        this.allThreadsFinished = allThreadsFinished;
        // 快照会合点：见字段注释（--sweep 共用同一份编排对象，回查会串档）。
        this.rendezvous = script instanceof RendezvousReporter reporter
                ? java.util.List.copyOf(reporter.rendezvousStats())
                : java.util.List.of();
        // 两段各自成对象：报告里要按段给数，而"这段是多少"完全由边界快照 + 该段的直方图决定。
        // 爬坡段的延迟直方图就是 metrics.latency()（边界前的样本），稳态段是 metrics.steadyLatency()。
        this.rampUpSegment = FleetMetrics.Segment.between(FleetMetrics.Counters.zero(), rampUpEnd,
                metrics.latency(), metrics.loginLatency());
        this.steadySegment = FleetMetrics.Segment.between(rampUpEnd, metrics.counters(),
                metrics.steadyLatency(), metrics.steadyLoginLatency());
    }

    public FleetMetrics metrics() {
        return metrics;
    }

    public FleetConfig config() {
        return config;
    }

    public PlayerScript script() {
        return script;
    }

    public Duration elapsed() {
        return elapsed;
    }

    /** 爬坡段时长（配置值）。 */
    public Duration rampUpElapsed() {
        return rampUpElapsed;
    }

    /**
     * 稳态段时长。{@link #throughput()} 与 {@link #latency()} 的分母都是它。
     */
    public Duration steadyElapsed() {
        return steadyElapsed;
    }

    /** 稳态窗口开始时已经上线的玩家数。 */
    public int connectedAtSteadyStart() {
        return connectedAtSteadyStart;
    }

    /** 爬坡段（启动 → 稳态窗口开始）的读数。 */
    public FleetMetrics.Segment rampUpSegment() {
        return rampUpSegment;
    }

    /** 稳态段的读数：承载量结论只该看这一段。 */
    public FleetMetrics.Segment steadySegment() {
        return steadySegment;
    }

    /** 稳态段的业务延迟直方图（= {@link #steadySegment()} 的那一份）。 */
    public LatencyHistogram latency() {
        return steadySegment.latency();
    }

    /** 稳态段的登录延迟直方图。 */
    public LatencyHistogram loginLatency() {
        return steadySegment.loginLatency();
    }

    public int playersRequested() {
        return playersRequested;
    }

    /**
     * 本轮实际同时在线过的最多玩家数。
     * <p>
     * 为什么它比 {@link #playersRequested()} 重要：<b>承载量必须按峰值算</b>。
     * 如果配置了 500 个玩家但峰值只有 320，那么这一轮什么都没证明 —— 320 之后的结论是
     * "压测端先到顶了"，不是"服务端撑不住 500"。所以结论的前提清单里要带上它。
     */
    public int peakConnectedPlayers() {
        return peakConnectedPlayers;
    }

    /**
     * 本轮掉队的玩家数（登录没成功、或线程没在收尾窗口内结束）。
     * <p>
     * {@code >0} 时承载量结论不成立：那说明这一轮压根没把配置的玩家数跑起来。
     */
    public int playersNotFinished() {
        return playersNotFinished;
    }

    public double throughput() {
        return steadySegment.throughput(steadyElapsed);
    }

    /**
     * 每个玩家每秒发出的请求数（请求/秒/玩家）。
     * <p>
     * 这个数字让不同规模的测试可以对比：如果 100 玩家时它是 8、1000 玩家时掉到 2，
     * 说明服务端已经在排队 —— 总吞吐可能还在涨，但单玩家体验已经垮了。
     */
    public double requestsPerPlayerPerSecond() {
        return playersRequested == 0 ? 0.0 : throughput() / playersRequested;
    }

    /**
     * 本轮是否"干净"：既能用来说明承载量，又没有前提问题。
     * <p>
     * 干净 = 无超时 + 无断连 + 无协议错 + 无登录失败 + 无玩家掉队（{@link #capacityDegraded()}）
     * <b>并且</b> 峰值在线达到配置的玩家数、稳态时长跑满、没有玩家中途退出（{@link #setupDegraded()}）。
     * 注意它<b>不要求</b>零业务拒绝：结义宝箱没得领之类的业务拒绝是正常的，不代表承载量有问题 ——
     * 但前提是脚本能容忍它；被业务拒绝直接带走的玩家会让这一轮的负载不再是配置的量。
     * <p>
     * 为什么要加后半段：只按前半段判时，出现过这样的假绿 ——
     * 脚本第一条请求就被业务拒绝，10 个玩家 2.0 秒跑完（配置 10 秒）、峰值在线 4/10，
     * 报告却写"干净 → 这个玩家数承载得住"。那一轮其实什么都没测出来。
     */
    public boolean isClean() {
        return !capacityDegraded() && !setupDegraded();
    }

    /**
     * 服务端承不住的证据：超时、断连、协议错、登录失败、玩家线程没在收尾窗口内结束。
     * <p>
     * 这一类才对应"要调窗口/调配置/加机器"。
     */
    public boolean capacityDegraded() {
        return !allThreadsFinished
                || playersNotFinished > 0
                || metrics.timeouts() > 0
                || metrics.disconnects() > 0
                || metrics.protocolErrors() > 0
                || metrics.loginsFailed() > 0;
    }

    /**
     * 这一轮压根没按配置跑起来的证据：峰值在线不足、稳态时长没跑满、有玩家中途退出。
     * <p>
     * 这一类<b>不是</b>容量问题，处理方向也完全不同（对齐脚本与业务前提、确认账号可用、
     * 确认目标服上该业务已开放），所以必须与 {@link #capacityDegraded()} 分开报出来。
     */
    public boolean setupDegraded() {
        return peakConnectedPlayers < playersRequested
                || metrics.abortedPlayers() > 0
                || !steadyStateReached()
                || rendezvousWaitedOut();
    }

    /**
     * 跨玩家会合点里有没有人等到超时。
     * <p>
     * 这属于<b>前提问题</b>而不是容量问题，所以并进 {@link #setupDegraded()}：
     * 它意味着"某一组的另一半没跑到发布那一步"（登录失败 / 建队被拒 / 被业务拒绝带走），
     * 于是这一轮的负载没有按配置成立 —— 拿它谈承载量会把"脚本没跑通"算成"服务端撑不住"。
     * <p>
     * 判据只看"等超时"，与额度判定只看 {@code denied} 同一口径：
     * 「发布 &gt; 取走」可能是发布方先跑完而取用方还在等，不是错。
     */
    public boolean rendezvousWaitedOut() {
        return rendezvous.stream().anyMatch(stat -> !stat.healthy());
    }

    /**
     * 本轮的会合点状态快照（构造时取的那一份）。
     * <p>
     * 公开给报告层与用例：用例要能断言"第一档的数不会因为第二档跑过而变化"，
     * 而那正是"共用同一份编排对象"这个事实带来的风险。
     */
    public java.util.List<RendezvousStat> rendezvousStats() {
        return rendezvous;
    }

    /**
     * 稳态时长是否跑满。
     * <p>
     * {@code iterationsPerPlayer > 0} 是"每玩家跑满固定轮数"的短促测试，本来就不按时长收工，
     * 直接算跑满。按时长跑的轮次留 5% 余量：收工判定有调度误差，卡在 100% 会把正常轮次误判成退化。
     */
    private boolean steadyStateReached() {
        if (config.iterationsPerPlayer() > 0) {
            return true;
        }
        long configured = config.duration().toMillis();
        return configured <= 0 || steadyElapsed.toMillis() * 100 >= configured * 95;
    }

    /**
     * 退化原因的一段话，供报告直接引用。
     * <p>
     * 把两类原因分开写是刻意的：只有"超时 N/断连 N"时人会去调窗口，而
     * "峰值在线 4/10、实际耗时 2.0s（配置 10s）、中途退出 10 个玩家"说明要先修脚本或业务前提。
     * 混成一句"不干净"会让人在错误的方向上调参。
     */
    public String degradationSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("超时 ").append(metrics.timeouts())
                .append("、断连 ").append(metrics.disconnects())
                .append("、协议错 ").append(metrics.protocolErrors())
                .append("、登录失败 ").append(metrics.loginsFailed());
        if (setupDegraded()) {
            sb.append("；峰值在线 ").append(peakConnectedPlayers).append('/').append(playersRequested);
            // 时长只在"按时长跑"的轮次里才有意义：iterationsPerPlayer > 0 是每玩家跑满固定轮数的
            // 短促测试，写一句"实际耗时 0.1s（配置 60s）"会让人以为时长没跑满是个问题。
            if (config.iterationsPerPlayer() == 0) {
                sb.append("、实际耗时 ").append(String.format(Locale.ROOT, "%.1fs", elapsed.toMillis() / 1000.0))
                        .append("（配置 ").append(config.duration().toSeconds()).append("s）");
            }
            if (metrics.abortedPlayers() > 0) {
                sb.append("、中途退出 ").append(metrics.abortedPlayers()).append(" 个玩家");
            }
            if (rendezvousWaitedOut()) {
                sb.append("、多玩家会合点等超时（有取用方没等到发布方）");
            }
        }
        return sb.toString();
    }

    /**
     * 把时长渲染成人能读的形式：小于 1 秒用毫秒，否则用秒（一位小数）。
     * <p>
     * 为什么需要它：爬坡段的 auto 值是"错峰 × 玩家数"，小规模跑（例如 3ms × 10 玩家 = 30ms）
     * 用 {@code toSeconds()} 渲染会打成 <b>"0 秒"</b> —— 读起来像"没分段"，
     * 而实际上是"分了一段很短的"。同一份渲染只留这一个定义，避免两处各写一遍后漂移。
     */
    public static String humanDuration(Duration value) {
        return value.toMillis() < 1000
                ? value.toMillis() + " ms"
                : String.format(Locale.ROOT, "%.1f s", value.toMillis() / 1000.0);
    }

    /**
     * 渲染成人可读的报告。
     */
    public String render() {
        // 承载量与延迟都用<b>稳态段</b>的口径：爬坡段是"人还没齐"的窗口，
        // 拿它算吞吐会把"还没上线"读成"服务端扛不住"。
        LatencyHistogram latency = latency();
        LatencyHistogram login = loginLatency();
        FleetMetrics.Segment ramp = rampUpSegment;
        FleetMetrics.Segment steady = steadySegment;
        StringBuilder out = new StringBuilder(2048);
        String rule = "─".repeat(78);

        out.append(rule).append('\n');
        out.append("压测舰队结果：").append(config.name()).append('\n');
        out.append(rule).append('\n');
        out.append("目标          : ").append(config.targetUri())
                .append("  (载体=").append(config.transport()).append(")\n");
        out.append("脚本          : ").append(script.name()).append(" — ").append(script.description()).append('\n');
        out.append("配置          : 玩家=").append(playersRequested)
                .append(", 时长=").append(config.duration().toSeconds()).append("s")
                .append(", 错峰=").append(config.loginStaggerMs()).append("ms")
                .append(", 爬坡=").append(humanDuration(rampUpElapsed))
                .append(config.isRampUpExplicit() ? "(指定)" : "(auto=错峰×玩家数)")
                .append(", 思考时间=").append(config.thinkTimeMs()).append("ms")
                .append(", 并发=").append(config.threads() > 0 ? config.threads() + " 平台线程" : "虚拟线程")
                .append('\n');
        out.append("实际耗时      : ").append(elapsed.toMillis() / 1000.0).append(" s（爬坡 ")
                .append(humanDuration(rampUpElapsed)).append(" + 稳态 ")
                .append(humanDuration(steadyElapsed)).append("）\n");
        if (config.burstPerRound() > 0) {
            // 必须写出来：不写的话"请求数涨了"会被读成"模块被压得更狠了"。
            // 补发的<b>是什么</b>由脚本说明（引擎不认识具体业务），
            // 所以这里只拼数量，说明文字取 PlayerScript#burstDescription。
            String what = script.burstDescription();
            out.append("轻请求突发    : 每轮末尾连续 ").append(config.burstPerRound())
                    .append(" 条 ").append(what.isEmpty() ? "(脚本未说明补发的是什么)" : what)
                    .append('\n');
        }
        out.append('\n');

        // 分段：爬坡段与稳态段是<b>两个不同的问题</b>。爬坡段回答"登录铺得开吗"，
        // 稳态段回答"上线之后扛得住吗"。混成一个窗口时，前者会把后者的数拖低。
        out.append("── 分段 ──\n");
        out.append(String.format(Locale.ROOT,
                "爬坡段        : %s —— 登录 %d / 失败 %d，业务 %d 请求，吞吐 %.1f 请求/秒%n",
                humanDuration(rampUpElapsed), ramp.loginsOk(), ramp.loginsFailed(), ramp.attempts(),
                ramp.throughput(rampUpElapsed)));
        out.append(String.format(Locale.ROOT,
                "稳态段        : %.1fs（配置 %ds）—— 起点在线 %d/%d，期间新增登录 %d / 失败 %d%n",
                steadyElapsed.toMillis() / 1000.0, config.duration().toSeconds(),
                connectedAtSteadyStart, playersRequested, steady.loginsOk(), steady.loginsFailed()));
        out.append("                稳态段里继续登录的新人照常计入（线上就是登录与业务并存）\n");
        if (connectedAtSteadyStart < playersRequested) {
            // 这一条必须点出来：起点在线不足会让"稳态段"根本不是稳态，
            // 而报告上它和"服务端撑不住"长得一模一样（都是吞吐偏低 + 峰值在线不足）。
            out.append("                ⚠ 稳态起点只有 ").append(connectedAtSteadyStart).append('/')
                    .append(playersRequested).append(" 在线：爬坡段 ")
                    .append(humanDuration(rampUpElapsed)).append(" 对这么多玩家太短 —— ");
            if (rampUpElapsed.isZero()) {
                out.append("先显式给一个 --rampUp（例如 30 秒），让全员上线再开稳态窗口\n");
            } else {
                // 按"这一轮<b>观测到</b>的登录速率"外推，而不是按经验常数：
                // 登录速率随玩家数变化（实测 30 人约 3.7 个/秒、128 人约 2.9 个/秒），
                // 写死一个常数会在规模一变就给出错的建议 —— 实测踩过：
                // 用 20s 只上了 43/60，而报告建议"调到 12 秒"（比现状还短）。
                long suggested = (long) Math.ceil(rampUpElapsed.toSeconds()
                        * (double) playersRequested / Math.max(1, connectedAtSteadyStart));
                out.append("按这一轮观测到的登录速率外推，全员上线约需 ").append(Math.max(1, suggested))
                        .append(" 秒，请把 --rampUp 调到这个值左右\n");
            }
        }
        out.append('\n');

        out.append("── 承载（稳态段）──\n");
        out.append(String.format(Locale.ROOT, "登录成功/失败 : %d / %d（全程；其中稳态段 %d / %d）%n",
                metrics.loginsOk(), metrics.loginsFailed(), steady.loginsOk(), steady.loginsFailed()));
        out.append(String.format(Locale.ROOT, "峰值在线      : %d / %d 个玩家%s%n",
                peakConnectedPlayers, playersRequested,
                peakConnectedPlayers < playersRequested
                        ? "（有玩家没连上，承载量应按峰值算，不是按配置的玩家数）"
                        : ""));
        if (playersNotFinished > 0) {
            out.append(String.format(Locale.ROOT,
                    "未收尾        : %d 个玩家线程在 30s 内没有结束（可能有连接卡住）%n", playersNotFinished));
        }
        out.append(String.format(Locale.ROOT, "请求总数      : %d（成功 %d）—— 稳态段；全程 %d（成功 %d）%n",
                steady.attempts(), steady.successes(), metrics.attempts(), metrics.successes()));
        if (steady.successes() > steady.attempts()) {
            // 就地解释，别让读者以为计数坏了：见 FleetMetrics.Segment 的边界效应说明。
            out.append("                （稳态段成功数多于请求数：有 ")
                    .append(steady.successes() - steady.attempts())
                    .append(" 条请求跨在分段边界上 —— 发出算爬坡段、收到响应算稳态段）\n");
        }
        out.append(String.format(Locale.ROOT, "吞吐          : %.1f 请求/秒   单玩家 %.2f 请求/秒%n",
                throughput(), requestsPerPlayerPerSecond()));
        out.append(String.format(Locale.ROOT, "上行/下行     : %.2f / %.2f MB%n",
                steady.bytesSent() / 1048576.0, steady.bytesReceived() / 1048576.0));
        out.append('\n');

        out.append("── 延迟（毫秒，稳态段）──\n");
        out.append(String.format(Locale.ROOT, "业务  平均 %.3f   p50 %.3f   p95 %.3f   p99 %.3f   最大 %.3f  样本 %d%n",
                latency.meanMicros() / 1000.0, latency.percentileMicros(0.50) / 1000.0,
                latency.percentileMicros(0.95) / 1000.0, latency.percentileMicros(0.99) / 1000.0,
                latency.maxMicros() / 1000.0, latency.count()));
        if (login.count() == 0) {
            // 稳态段没有登录是**好**事（全员在爬坡段就上完了），但打一排 0.000 会被读成
            // "登录延迟是 0"或"统计坏了"。直接说清是哪种情况。
            out.append("登录  （本段没有登录发生 —— 全员都在爬坡段上完了）\n");
        } else {
            out.append(String.format(Locale.ROOT,
                    "登录  平均 %.3f   p50 %.3f   p95 %.3f   p99 %.3f   最大 %.3f  样本 %d%n",
                    login.meanMicros() / 1000.0, login.percentileMicros(0.50) / 1000.0,
                    login.percentileMicros(0.95) / 1000.0, login.percentileMicros(0.99) / 1000.0,
                    login.maxMicros() / 1000.0, login.count()));
        }
        out.append('\n');

        // 多玩家交互：只在真的用了会合点时出现。
        // 为什么不并进"分段"里：那是"负载怎么铺开"的信息，而这是"负载有没有成立"的信息 ——
        // 两者读法不同（前者看吞吐，后者看有没有人等到超时），混在一起会让后者被忽略。
        if (!rendezvous.isEmpty()) {
            out.append("── 多玩家交互 ──\n");
            for (RendezvousStat stat : rendezvous) {
                out.append(String.format(Locale.ROOT,
                        "会合点        : %s —— 发布 %d / 取走 %d / 等超时 %d%s%n",
                        stat.channel(), stat.published(), stat.taken(), stat.waitedOut(),
                        stat.healthy() ? ""
                                : "   ← 有取用方没等到发布方，这一轮的前提没成立"));
            }
            out.append("                判据是「等超时」（精确信号）：它 > 0 说明某一组的另一半没跑到发布那一步。\n");
            out.append("                「发布 > 取走」本身不是错：发布方可能先跑完而取用方还在等。\n");
            out.append('\n');
        }

        out.append("── 失败与代价 ──\n");
        out.append(String.format(Locale.ROOT, "传输成功率    : %.3f%%（收到成功响应 / 请求总数）%n",
                metrics.transportSuccessRate() * 100.0));
        out.append(String.format(Locale.ROOT, "业务成功率    : %.3f%%（业务码被接受 / 请求总数）%n",
                metrics.businessSuccessRate() * 100.0));
        out.append(String.format(Locale.ROOT, "超时 / 断连   : %d / %d%n", metrics.timeouts(), metrics.disconnects()));
        out.append(String.format(Locale.ROOT, "协议错 / 业务 : %d / %d%n",
                metrics.protocolErrors(), metrics.businessErrors()));
        out.append(String.format(Locale.ROOT, "其它失败      : %d%n", metrics.otherErrors()));
        out.append(String.format(Locale.ROOT, "重连次数      : %d%n", metrics.reconnects()));
        java.util.List<String> causes = metrics.failureSamples();
        if (!causes.isEmpty()) {
            out.append("失败原因（去重，最多 ").append(causes.size()).append(" 条）:\n");
            for (String cause : causes) {
                out.append("  - ").append(cause).append('\n');
            }
        }
        out.append('\n');

        out.append("── 判定 ──\n");
        if (isClean()) {
            out.append("干净：全部玩家全程在线，跑满稳态时长，无超时、无断连、无协议错。\n")
                    .append("      → 这个玩家数承载得住。可以往上加玩家再测，直到出现不干净。\n");
        } else {
            out.append("不干净：").append(degradationSummary()).append('\n');
            if (capacityDegraded()) {
                out.append("      → 有服务端承不住的证据；把它作为上限，找出第一个不干净的点。\n");
            }
            if (setupDegraded()) {
                out.append("      → 但退化里含前提问题（峰值在线不足 / 时长没跑满 / 玩家中途退出）：\n")
                        .append("        这不是容量问题，先对齐脚本与业务前提（例如该业务在本服是否已开放、")
                        .append("账号是否可用）再重测。\n");
                if (rendezvousWaitedOut()) {
                    out.append("        其中「多玩家交互」有取用方等超时：说明某一组的另一半没跑到发布那一步\n")
                            .append("        （登录失败 / 建队或养成被拒 / 取队号超时）。先让每一组都配上对，\n")
                            .append("        再看承载量 —— 配对不上的那一半玩家等于没在压。\n");
                }
            }
        }
        out.append(rule).append('\n');
        return out.toString();
    }

    /**
     * 一行历史记录：跨轮次对比用。
     */
    public String historyLine() {
        LatencyHistogram latency = latency();
        LatencyHistogram login = loginLatency();
        FleetMetrics.Segment steady = steadySegment;
        List<String> cells = new ArrayList<>();
        cells.add(config.name());
        cells.add(config.targetUri());
        cells.add(script.name());
        cells.add(String.valueOf(playersRequested));
        cells.add(String.valueOf(config.duration().toSeconds()));
        cells.add(String.format(Locale.ROOT, "%.1f", throughput()));
        cells.add(String.format(Locale.ROOT, "%.3f", latency.percentileMicros(0.50) / 1000.0));
        cells.add(String.format(Locale.ROOT, "%.3f", latency.percentileMicros(0.95) / 1000.0));
        cells.add(String.format(Locale.ROOT, "%.3f", latency.percentileMicros(0.99) / 1000.0));
        cells.add(String.format(Locale.ROOT, "%.3f", login.percentileMicros(0.95) / 1000.0));
        cells.add(String.valueOf(steady.attempts()));
        cells.add(String.valueOf(steady.successes()));
        cells.add(String.valueOf(metrics.timeouts()));
        cells.add(String.valueOf(metrics.disconnects()));
        cells.add(String.valueOf(metrics.loginsFailed()));
        cells.add(verdictCode());
        return String.join("\t", cells);
    }

    /**
     * 判定码：跨运行趋势表里的那一列。
     * <p>
     * 刻意把前提类退化与容量类退化分开写：趋势表是拿来判断"改了参数之后承载力有没有变好"的，
     * 一行只写 DEGRADED 会让人把它当容量退化，进而去调窗口 —— 而实际上要先修脚本或业务前提。
     * 取值：
     * <ul>
     *   <li>{@code clean} —— 两个层面都满足，可用来谈承载量；</li>
     *   <li>{@code DEGRADED} —— 有服务端承不住的证据（超时/断连/协议错/登录失败/掉队）；</li>
     *   <li>{@code DEGRADED(前提)} —— 这一轮没按配置跑起来（峰值在线不足/时长没跑满/中途退出）。</li>
     * </ul>
     */
    public String verdictCode() {
        if (isClean()) {
            return "clean";
        }
        return setupDegraded() ? "DEGRADED(前提)" : "DEGRADED";
    }

    /**
     * 历史表表头（与 {@link #historyLine()} 一一对应；改了那边就要改这边）。
     * <p>
     * 性能列（吞吐/分位数/请求数）带 {@code 稳态} 前缀：它们只覆盖稳态段。
     * 失败列（超时/断连/登录失败）<b>不</b>带前缀，因为判定用的是全程口径 ——
     * 爬坡段里的失败同样是"服务端承不住"的证据，不该因为落在另一个窗口就被忽略。
     */
    public static String historyHeader() {
        return String.join("\t", "轮次", "目标", "脚本", "玩家数", "时长s",
                "稳态吞吐/s", "稳态p50ms", "稳态p95ms", "稳态p99ms", "稳态登录p95ms",
                "稳态请求数", "稳态成功数", "超时", "断连", "登录失败", "判定");
    }
}
