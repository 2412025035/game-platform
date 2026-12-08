package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorPermitExpansion;
import com.zyd.game.actor.pool.ActorPermitExpansionListener;
import com.zyd.game.actor.pool.ActorRuntimeConfig;
import com.zyd.game.actor.pool.ActorRuntimeMonitor;
import com.zyd.game.actor.pool.ModuleActorEntry;
import com.zyd.game.actor.pool.ModulePermitStats;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 周期性把<b>每个模块的并发额度使用情况</b>打到日志。我只读、不改任何运行态。
 * <p>
 * <b>为什么需要它</b>：{@code actor_runtime.xml} 的 {@code <Module name="..." maxConcurrentTasks="..."/>}
 * 是"按模块分配资源"的唯一手段，但要给某个模块定多少额度，必须有<b>运行数据</b>：
 * 额度给小了，这个模块的吞吐被限制住（而表现只是"慢"，不报错）；给大了，白占窗口与内存。
 * 在这之前 {@link ActorRuntimeMonitor#modulePermitSnapshot()} 虽然已经实现了，但
 * <b>生产代码里没有任何地方调用它</b> —— 也就是说这个观测出口只存在于压测工程里，
 * 线上拿不到数据，于是 {@code <Module>} 只能靠猜。
 * <p>
 * 每次上报一行/模块，形如：
 * <pre>{@code
 * <ActorModulePermit> module=sworn_user, profile=SWORN, permit=128, source=default(Common), inFlight=37, peak=41, usage=29%, denied=0（本周期）  ← 本周期峰值 41 / 额度 128（不到一半）：额度有富余，可按峰值留 1.5~2 倍余量后调小
 * <ActorModulePermit> module=sworn_team, profile=SWORN, permit=64, source=override(<Module>), inFlight=64, peak=64, usage=100%, denied=812（本周期）  ← 本周期被额度挡回去 812 次：额度不够，考虑加大 <Module name="sworn_team"/> 的值
 * <ActorModulePermit> module=sworn_global, profile=SWORN, permit=128, source=default(Common), inFlight=0, peak=0, usage=0%, denied=0（本周期）  ← 本周期未观察到额度获取（peak=0）：数据不足，既不能据此加大也不能据此调小；先确认这一轮到底有没有流量进这个模块
 * }</pre>
 *
 * <h2>怎么用它给 {@code <Module>} 定值</h2>
 * 下面四条与 {@link #lines} 里的分支<b>一一对应，这是唯一的判据词典</b>（改代码必须同步改这里）：
 * <ol>
 *   <li>{@code denied}（本周期增量）&gt; 0 → 额度<b>不够</b>，加大该模块的值。这是唯一"确定不够"的证据；</li>
 *   <li>{@code peak == 0} → <b>数据不足</b>：本周期没有观察到任何额度获取，既不能据此加大、也不能据此调小。
 *       先确认这一轮到底有没有流量进这个模块 —— 流量没进 Actor（走读模型、被上游挡住、建队失败）时
 *       报出来的就是这一行，而它长得和"这个模块很闲"一模一样；</li>
 *   <li>{@code denied == 0} 且 {@code peak >= 1} 且 {@code peak * 2 <= permit} → 额度有富余，可以调小，
 *       把余量让给别人；</li>
 *   <li>{@code usage >= 90%} 且无拒绝 → 可能只是刚好忙、也可能下游到顶，<b>先看吞吐是否已到平台期</b>
 *       再决定 —— 此时加额度只会让排队变长。</li>
 * </ol>
 * 两个容易读错的地方：
 * <ul>
 *   <li>判据是 {@code denied} 而不是 {@code usage}：{@code usage} 是采样值，
 *       分不清"这个模块只是忙"和"它被额度限制住了"；{@code denied} 只在<b>确实拿不到额度</b>时 +1，
 *       是精确信号（见 {@link ModulePermitStats#deniedAcquires()}）。</li>
 *   <li>判"富余"必须看 {@code peak}（区间高水位）而不是 {@code inFlight}（瞬时值），
 *       并且必须带上 {@code peak >= 1} 的前提：瞬时值低只说明"这一刻刚好不忙"。
 *       <b>实测踩到过</b>：2026-09-29 主服 + 跨服连续 157 个周期、3 个模块全部 {@code peak=0, denied=0}，
 *       那 157 行是"没流量"（远端共享跨服占着建队入口，`Can't find method` 59 条），
 *       而不是"额度配大了" —— 当时那几行没有任何注解，只能靠人去猜。</li>
 * </ul>
 *
 * <h2>还有一件事：找出"配了但没生效"的 {@code <Module>}</h2>
 * 模块名写错时，覆盖会<b>静默</b>回退到 {@code Common.moduleMaxConcurrentTasks}。
 * 这里把"配置里出现过的名字"与"实际登记过的模块"做差集，每个未匹配的名字只告警一次。
 *
 * <h2>生命周期与开销</h2>
 * <ul>
 *   <li>首个模块登记时启动（{@link ModuleActorEntry} 构造路径），幂等；</li>
 *   <li><b>单线程 daemon</b>：JVM 退出不需要等它，也不需要显式关闭；</li>
 *   <li>关闭时丢失的内容：只是最后不到一个周期的采样 —— 这个数据本来就是趋势性的，
 *       丢一个周期不影响任何判断（这也是它不需要 MUST_CONSUME 语义的原因）；</li>
 *   <li>周期任务本身不做任何锁操作，只读 {@code Semaphore.availablePermits()}、一个原子计数与
 *       各模块的区间峰值，因此不会与 dispatcher 争抢，所以不会影响被测系统的吞吐；</li>
 *   <li>周期由系统属性 {@link #INTERVAL_PROPERTY} 控制（毫秒），{@code <= 0} 表示关闭；</li>
 *   <li><b>观测面总开关关闭时这个线程根本不启动</b>（{@link ActorObservation}，生产默认关闭）：
 *       关掉之后 {@code peak} 与 {@code denied} 都不再维护，所以"日志里没有上报行"≠"额度没问题"，
 *       而是"没人看"—— 要定 {@code <Module>} 就必须先打开它。
 *       为了让这个区别不必靠人记忆，关闭时会由 {@link #disabledNotice()} 打<b>一行</b>启动声明
 *       （只说"没收集"与"开关放哪"，不含任何会被误读的数字）。</li>
 * </ul>
 */
public final class ModulePermitReporter {

    /**
     * 上报周期（毫秒）。我用 {@code <= 0} 表示关闭，与"总开关"分开：一个管跑不跑，一个管多久打一行。
     * <p>
     * 默认 60 秒：一次上报每模块一行，3 个模块就是每分钟 3 行 ——
     * 对日志量可以忽略，而对"额度够不够"这种趋势判断已经足够密。
     * <p>
     * <b>名字是冻结的运行时契约</b>；2026-10-27 删掉了旧前缀的兜底名（见
     * {@link ActorObservation#ENABLED_PROPERTY} 里同一处置的理由）。
     */
    static final String INTERVAL_PROPERTY = "com.zyd.game.actor.pool.modulePermitReportMillis";

    /** 默认上报周期。我取 60 秒：够看出趋势，又不至于把日志刷爆。 */
    static final long DEFAULT_INTERVAL_MILLIS = 60_000L;

    /** 启动幂等标记。我加它是为了多模块登记时只启动一个周期任务。 */
    private static final AtomicBoolean STARTED = new AtomicBoolean(false);

    /** "关闭"提示的幂等标记。我只在总开关关闭时用它，且与 {@link #STARTED} 互斥。 */
    private static final AtomicBoolean ANNOUNCED_OFF = new AtomicBoolean(false);

    /** 上次上报时的 {@code deniedAcquires} 基线。我用它算本周期增量 —— 累计值看不出"这一分钟有没有被挡"。 */
    private static final Map<String, Long> LAST_DENIED = new ConcurrentHashMap<>();

    /** 已告警过的"配了但没登记"的模块名。我要求每个只报一次，避免每分钟刷屏。 */
    private static final Set<String> WARNED_UNMATCHED = ConcurrentHashMap.newKeySet();

    private ModulePermitReporter() {
    }

    /**
     * 额度扩容的外部通知出口。默认 {@code null}（只有日志）。
     * <p>
     * {@code volatile}：由任意线程注册（{@link ActorRuntimeMonitor#setPermitExpansionListener}），
     * 由上报线程读取。它只影响"要不要多写一条通知"，读到旧值最多让一次扩容的通知晚一拍。
     */
    private static volatile ActorPermitExpansionListener expansionListener;

    /**
     * 注册/清除扩容通知监听器（{@code null} = 清除）。
     * <p>
     * 只允许一个：多个监听器会让"谁在写库"变得不确定，而这里本来就是"一个进程一个 GM 通道"。
     */
    public static void setExpansionListener(ActorPermitExpansionListener listener) {
        expansionListener = listener;
    }

    /**
     * 对"本周期确实被额度挡回去过"的模块尝试扩容一步，并返回要打印的扩容行。
     * <p>
     * <b>判据只有一条</b>：{@code denied} 增量 {@code > 0}。它在"确实拿不到额度"时才 +1，
     * 所以不会把"只是忙"误判成"额度不够"（{@code usage} 是采样值，会）。
     * <p>
     * <b>为什么在这里而不是调度路径上</b>：扩容要改"Σ额度"，必须与登记互斥；而调度路径
     * 每毫秒都在跑，不能去抢那把锁。周期上报天然是低频的（默认 60 秒），
     * 一次扩容也只抬 +50%，几个周期内逼近真实需求，不会因为"晚一分钟"而出问题。
     * <p>
     * <b>通知失败不能影响上报</b>：监听器（例如写库给 GM）抛异常时只记 WARN 并继续 ——
     * 但每次都记，所以"通知一直在失败"能从日志里看出来。
     */
    private static List<String> expandDeniedModules(List<ModulePermitStats> stats) {
        return expandDeniedModules(stats, LAST_DENIED, ActorManager.INSTANCE::tryExpandModulePermit);
    }

    /**
     * {@link #expandDeniedModules(List)} 的可测内核：拒绝对照基线与"真正去扩"的动作都由参数给出。
     * <p>
     * 抽出来是为了能<b>同步</b>断言三件事而不必制造真实拥堵：增量怎么算（累计值相减）、
     * 什么情况下不扩（增量 0 / 扩容返回 null）、扩了之后那行写什么。
     * 真实路径里 {@code expander} 是 {@link ActorManager#tryExpandModulePermit}。
     *
     * @param lastDenied 上次上报的 {@code deniedAcquires} 基线（会被本方法读取，不修改）
     * @param expander   给定模块与增量，返回扩容事件；{@code null} 表示没扩
     */
    static List<String> expandDeniedModules(
            List<ModulePermitStats> stats,
            Map<String, Long> lastDenied,
            java.util.function.BiFunction<String, Long, ActorPermitExpansion> expander
    ) {
        List<String> expansionLines = new ArrayList<>();
        for (ModulePermitStats stat : stats) {
            Long previous = lastDenied.get(stat.module());
            long delta = previous == null ? stat.deniedAcquires() : stat.deniedAcquires() - previous;
            if (delta <= 0L) {
                continue;
            }
            ActorPermitExpansion expansion;
            try {
                expansion = expander.apply(stat.module(), delta);
            } catch (Throwable t) {
                // 扩容失败（例如预算校验抛错）绝不能打断上报：这一轮少扩一次是可接受的，
                // 而"上报线程挂掉"会让之后所有观测一起消失。
                ActorLog.defaultLog.warn(
                        "<ActorModulePermit> module permit expansion failed, module={}, deniedInWindow={}",
                        stat.module(), delta, t);
                continue;
            }
            if (expansion == null) {
                continue;
            }
            expansionLines.add(expansionLine(expansion, delta));
            notifyExpansion(expansion);
        }
        return expansionLines;
    }

    /**
     * 一行"已扩容"的措辞。我让它带上<b>判据</b>（本周期被挡回多少次）与<b>上限</b>：
     * 只说"扩到 128"无法回答"为什么是 128"，也说不出"再扩就需要抬窗口了"。
     */
    static String expansionLine(ActorPermitExpansion expansion, long deniedInWindow) {
        return "<ActorModulePermit> EXPANDED " + expansion.summary()
                + "  ← 本周期被额度挡回去 " + deniedInWindow + " 次，已自动扩容（每次 +50%，"
                + "上限 maxPermits=" + expansion.maxPermits() + " 或该档位窗口余量，先到者生效）";
    }

    private static void notifyExpansion(ActorPermitExpansion expansion) {
        ActorPermitExpansionListener listener = expansionListener;
        if (listener == null) {
            return;
        }
        try {
            listener.onPermitExpanded(expansion);
        } catch (Throwable t) {
            ActorLog.defaultLog.warn(
                    "<ActorModulePermit> permit expansion listener failed, module={}, detail={}",
                    expansion.module(), expansion.summary(), t);
        }
    }

    /**
     * 启动周期上报。我让它幂等，并由模块登记路径调用 —— 那是所有服务端都会走的路。
     * <p>
     * 周期为 0 或负数时<b>什么都不做</b>（连线程都不建）—— 用不上观测的部署不该多一个线程。
     */
    public static void startIfNeeded() {
        if (!ActorObservation.ENABLED) {
            // 总开关关闭时我不启动上报。为什么不是"继续打印 peak=0 也行"：
            // peak=0 有两种含义 —— "这个模块这一轮真没流量"与"观测被关了"，
            // 而读的人只会按前者理解，得出"这个模块不需要额度"的反结论。
            // 观测面宁可什么都不输出，也不能输出会被误读的数字。
            //
            // 但"这次没开"本身必须可见（2026-09-22）：上面的取舍让关闭态**没有任何输出**，
            // 于是"日志里没有上报行"这件事同时对应"没开观测"和"开了但没流量"两种原因，
            // 只能靠人记得"没这行就是没开"。实测踩到：把 -D 写进 IDEA 的【程序实参】
            // （那是 main 的 args，不是 JVM 属性）后，进程照常启动、不报任何错，
            // 而 System.getProperty 返回 null → 观测静默关闭，人以为已经开了。
            // 所以这里补一行"关闭态声明"：不含任何会被误读的数字，只说状态与开关位置。
            if (ANNOUNCED_OFF.compareAndSet(false, true)) {
                ActorLog.defaultLog.info(disabledNotice());
            }
            return;
        }
        long interval = resolveIntervalMillis(System::getProperty);
        if (interval <= 0L) {
            return;
        }
        if (!STARTED.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "actor-module-permit-reporter");
            thread.setDaemon(true);
            return thread;
        });
        // 我把首次延迟设成一个周期：确保所有模块都已登记完（启动期是秒级，等 60 秒足够），
        // 否则会把"还没轮到登记"的模块误报成"配了但没登记"。
        executor.scheduleWithFixedDelay(() -> tick(interval), interval, interval, TimeUnit.MILLISECONDS);
        ActorLog.defaultLog.info(
                "<ActorModulePermit> module permit reporter started, intervalMillis={}"
                        + "（观测面由 -D{}=true 开启；{} 只是可选的调周期，不设即本值）",
                interval, ActorObservation.ENABLED_PROPERTY, INTERVAL_PROPERTY);
    }

    /**
     * 总开关关闭时的启动声明。我把它做成<b>纯函数</b>，好让用例直接断言措辞。
     * <p>
     * 为什么要有这一行：关闭态原本<b>一行都不打</b>，于是"日志里没有上报行"同时对应
     * "没开观测"与"开了但没流量"两种原因 —— 而这两种原因的处置完全相反
     * （前者去改启动参数，后者去查流量），只能靠人记得"没这行就是没开"。
     * 实测踩到：把 {@code -D} 写进 IDEA 的【程序实参】（那是 {@code main} 的 {@code args}，
     * 不是 JVM 系统属性）后进程照常启动、不报任何错，而
     * {@code System.getProperty} 返回 null → 观测静默关闭。
     * <p>
     * 所以这行刻意<b>不含任何数字</b>（不会被误读成"额度没问题"），
     * 只说两件事：这次没收集、开关应该放在哪。
     *
     * @return 关闭态的启动声明文本
     */
    static String disabledNotice() {
        return "<ActorModulePermit> observation is OFF (production default): peak/denied are NOT"
                + " collected, so a missing report line means 'not observed', not 'permit is fine'."
                + " Enable with -D" + ActorObservation.ENABLED_PROPERTY + "=true in the JVM options"
                + " (NOT the program arguments), then restart.";
    }

    /**
     * 解析上报周期（属性读取器由调用方给，便于单测）。
     * <p>
     * 空白或非法值回退到默认值而不是抛异常：这是观测开关，配错不该让服务起不来；
     * 实际生效值会由 {@link #startIfNeeded()} 打进日志，所以"配错"是可见的。
     */
    static long resolveIntervalMillis(java.util.function.Function<String, String> propertyReader) {
        return resolveIntervalMillis(propertyReader.apply(INTERVAL_PROPERTY));
    }

    static long resolveIntervalMillis(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_INTERVAL_MILLIS;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return DEFAULT_INTERVAL_MILLIS;
        }
    }

    /**
     * 一次上报。我在这里算要打印的行、更新基线，并对"配了但没登记"的 {@code <Module>} 各告警一次。
     * <p>
     * 返回行而不自己落日志，是为了让用例能<b>同步</b>断言整条链路
     * （采集 → 算增量 → 措辞）而不必去抓日志输出、也不必等一个周期 ——
     * 抓日志要引入日志实现依赖，等周期会让用例变慢且不稳定。
     *
     * @param intervalMillis 上报周期，仅用于措辞
     * @return 本次要打印的行（顺序与模块快照一致）
     */
    static List<String> reportOnce(long intervalMillis) {
        List<ModulePermitStats> stats = ActorManager.INSTANCE.modulePermitStats();
        List<String> lines = new ArrayList<>(lines(stats, LAST_DENIED, intervalMillis));
        // 扩容必须在更新基线之前做：它要用的正是"本周期增量"。
        lines.addAll(expandDeniedModules(stats));
        for (ModulePermitStats stat : stats) {
            LAST_DENIED.put(stat.module(), stat.deniedAcquires());
        }
        // 峰值是"区间"语义，所以我读完必须清零：否则下次上报会把两个区间的峰值混起来。
        // （表现是"某个周期明明空闲却报出很高的 peak"）。放在采集之后：
        // 本次打印的 peak 因此恰好覆盖"从上次清零到现在"这一整段。
        ActorManager.INSTANCE.resetModulePermitPeaks();
        warnUnmatchedModulesOnce();
        return lines;
    }

    /**
     * 周期任务体。我把 {@link #reportOnce(long)} 的结果落日志，逻辑全在那边，便于单测。
     * <p>
     * 观测失败绝不能影响服务：这里吞掉并降级成一条告警（例如日志实现本身出问题）。
     */
    private static void tick(long intervalMillis) {
        try {
            for (String line : reportOnce(intervalMillis)) {
                ActorLog.defaultLog.info(line);
            }
        } catch (Throwable t) {
            ActorLog.defaultLog.warn("<ActorModulePermit> module permit report failed", t);
        }
    }

    /**
     * 找出"配置里写了 {@code <Module>} 但没有任何模块登记"的名字。我要求每个只告警一次：这是"配了没生效"的唯一线索。
     * <p>
     * 保留它作为周期上报的入口（行为不变），但<b>启动期不再依赖它</b>：
     * 周期上报被观测开关门控，而这条检查必须在默认配置下也跑 —— 见
     * {@link #auditConfiguredModulesOnce()}。
     */
    private static void warnUnmatchedModulesOnce() {
        auditConfiguredModulesOnce();
    }

    /**
     * 找出"配置里写了 {@code <Module>} 但没有任何模块登记"的名字，并对每个只告警一次。
     * <p>
     * <b>与 {@link #reportOnce} 的关系</b>：周期上报也调它，但周期上报被
     * {@code ActorObservation.ENABLED} 门控、默认关闭 —— 所以本方法必须是<b>独立入口</b>，
     * 由启动路径无条件调用（{@code ActorRuntimeControl#auditConfiguredModules()}）。
     * 否则"配置的模块名写错"在默认部署下<b>一个字都不会提示</b>：覆盖不生效、额度仍用
     * {@code Common} 默认值，而启动日志的 {@code source=default(Common)} 与"故意没配"逐字一样。
     * <p>
     * 幂等：同一个名字只告警一次（{@link #WARNED_UNMATCHED}）。启动时调一次、周期上报再调，
     * 不会重复刷屏。
     *
     * @return 本次<b>新</b>告警的名字（已被告警过的不再返回）；无配置或全部匹配时返回空表
     */
    public static List<String> auditConfiguredModulesOnce() {
        Set<String> configured = ActorRuntimeConfig.getInstance().modulePermitOverrides().keySet();
        Set<String> registered = ActorManager.INSTANCE.registeredModules();
        List<String> warned = new ArrayList<>();
        for (String name : unmatchedConfiguredModules(configured, registered)) {
            if (WARNED_UNMATCHED.add(name)) {
                ActorLog.defaultLog.warn(
                        "<ActorModulePermit> 配置的 <Module> 没有任何模块登记，这条覆盖不会生效"
                                + "（额度仍用 Common.moduleMaxConcurrentTasks）：name={},"
                                + " 已登记的模块={}；多半是模块名写错了",
                        name, registered);
                warned.add(name);
            }
        }
        return warned;
    }

    /**
     * 可测核心：把额度快照转成要打印的行。我要求它<b>不改任何状态</b>，这样用例能直接断言。
     * <p>
     * 抽成静态纯函数是为了能直接断言措辞与判据，而不必去启动线程、等一个周期。
     *
     * @param stats          当前各模块的额度快照
     * @param previousDenied 上次上报时的 {@code deniedAcquires} 基线（缺失表示第一次上报）
     * @param intervalMillis 上报周期，仅用于措辞（{@code >0} 时说明"本周期"）
     */
    static List<String> lines(Collection<ModulePermitStats> stats,
                              Map<String, Long> previousDenied,
                              long intervalMillis) {
        List<String> result = new ArrayList<>(stats.size());
        for (ModulePermitStats stat : stats) {
            Long previous = previousDenied == null ? null : previousDenied.get(stat.module());
            long delta = previous == null ? stat.deniedAcquires() : stat.deniedAcquires() - previous;
            StringBuilder line = new StringBuilder(160);
            line.append("<ActorModulePermit> module=").append(stat.module())
                    .append(", profile=").append(stat.profile())
                    .append(", permit=").append(stat.maxConcurrentTasks())
                    .append(", source=").append(stat.permitSource())
                    .append(", inFlight=").append(stat.inFlight())
                    .append(", peak=").append(stat.peakInFlight())
                    .append(", usage=").append(stat.usagePercent()).append('%')
                    .append(", denied=").append(delta);
            if (intervalMillis > 0L) {
                line.append("（本周期）");
            }
            if (delta > 0L) {
                // 这是唯一"确定额度不够"的证据，所以我给一句可直接照做的建议。
                line.append("  ← 本周期被额度挡回去 ").append(delta)
                        .append(" 次：额度不够，考虑加大 <Module name=\"").append(stat.module())
                        .append("\"/> 的值");
            } else if (stat.peakInFlight() == 0) {
                // 本周期没观察到任何额度获取时，我判成"数据不足"，而不是"额度富余"。
                // 必须显式说出来：过去这里什么都不打，于是"没流量"和"很闲"在日志里长得一样，
                // 只能靠人去猜 —— 实测 157 个周期全是 peak=0 时，读的人第一反应是"额度配大了"。
                // 注意 peak=0 也可能伴随 inFlight>0（跨上报周期仍持有的许可），
                // 所以措辞只说"没有观察到额度获取"，不说"没有流量"。
                line.append("  ← 本周期未观察到额度获取（peak=0）：数据不足，"
                        + "既不能据此加大也不能据此调小；先确认这一轮到底有没有流量进这个模块");
            } else if (stat.usagePercent() >= 90) {
                // 采样贴顶但没有拒绝时我不下结论：可能只是刚好忙，也可能是下游到顶。
                line.append("  ← 本次采样占用 ≥90%（未出现额度拒绝）：先确认吞吐是否已到平台期，"
                        + "再决定加额度还是查下游");
            } else if (stat.peakInFlight() >= 1
                    && stat.peakInFlight() * 2 <= stat.maxConcurrentTasks()) {
                // 峰值不到额度一半时，我把它当"额度配大了"的直接证据。
                // 用 peak 而不是 inFlight 下这个结论：瞬时值低只说明"这一刻刚好不忙"，
                // 而 peak 低说明"整段时间都不忙"，后者才是能据以调小配置的证据。
                // 必须再要求 peak >= 1：peak=0 有两种解释 —— "真没流量"和"有流量但从不并发"，
                // 只有后者支持"调小额度"。不区分就会把"这个模块根本没被用过"说成"额度富余"，
                // 而按那句话去调小一个从未压过的模块，是把容量交给猜测。
                line.append("  ← 本周期峰值 ").append(stat.peakInFlight()).append(" / 额度 ")
                        .append(stat.maxConcurrentTasks())
                        .append("（不到一半）：额度有富余，可按峰值留 1.5~2 倍余量后调小");
            }
            result.add(line.toString());
        }
        return result;
    }

    /**
     * 可测核心：配置里出现过、但没有任何模块登记的名字。我要求能列出它们 —— 这些 {@code <Module>} 永远不会生效。
     */
    static List<String> unmatchedConfiguredModules(Set<String> configured, Set<String> registered) {
        List<String> unmatched = new ArrayList<>();
        if (configured == null || configured.isEmpty()) {
            return unmatched;
        }
        Set<String> registeredOrEmpty = registered == null ? Set.of() : registered;
        for (String name : configured) {
            if (!registeredOrEmpty.contains(name)) {
                unmatched.add(name);
            }
        }
        return unmatched;
    }
}
