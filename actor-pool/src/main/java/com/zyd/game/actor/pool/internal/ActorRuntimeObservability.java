package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorRecycleStats;
import com.zyd.game.actor.pool.ActorRuntimeStats;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * runtime 的<b>观测面</b>。我把四个计数器、快照组装与慢时间片告警收在这里，只碰计数器、不碰调度状态。
 * <p>
 * <b>为什么从 {@link ActorRuntime} 拆出来</b>（2026-09-28）：按项目既有判据
 * （见 {@code actor-virtual} 模块的 {@code copilot-instructions.md} §四）逐个候选过一遍后，它是唯一"只碰计数器"的簇 ——
 * 五个计数各只被 1~2 个方法引用、互不构成不变量；而 runtime 本体（窗口、两条队列、
 * dispatcher 自愈、关闭编排）里 {@code active} 被 11 个方法跨 5 个关注点引用，拆不得。
 * 拆完 runtime 的"编排"与"统计"不再混在同一个 1300 行文件里。
 * <p>
 * <b>拆的是"计数与组装"，不是"回收面状态"</b>：{@code recycledMailboxes} 留在 runtime ——
 * 它是回收语义的一部分（"因生命周期策略判定通过而摘除"），与回收器读数一起构成
 * {@link ActorRecycleStats}，由 runtime 组装后经 {@link ActorRuntimeObservabilityPort#recycleStats()}
 * 交给本类。放这里会让"谁拥有回收面状态"出现两个答案。
 *
 * <h2>四个计数器与各自的写入路径</h2>
 * <table border="1">
 *   <caption>谁在什么时候写、谁在读</caption>
 *   <tr><th>计数器</th><th>写入路径（都在冷/慢路径）</th><th>读者</th></tr>
 *   <tr><td>{@link #rejectedSubmissions}</td>
 *       <td>邮箱满导致提交被拒（背压）</td>
 *       <td>{@link ActorRuntimeStats#rejectedSubmissions()}（监控采样）</td></tr>
 *   <tr><td>{@link #scheduleFailures}</td>
 *       <td>把邮箱交给执行器失败（执行器不可用）</td>
 *       <td>{@link ActorRuntimeStats#scheduleFailures()}</td></tr>
 *   <tr><td>{@link #passivationFailures}</td>
 *       <td>passivation 未获批准（落库失败等）</td>
 *       <td>{@link ActorRuntimeStats#passivationFailures()}</td></tr>
 *   <tr><td>{@link #typePermitDenied}</td>
 *       <td>拿不到模块额度（该分支本来就要 park 1ms）</td>
 *       <td>{@code ActorManager#typePermitStats()} → {@code TypePermitReporter}</td></tr>
 * </table>
 * <p>
 * <b>没有一个计数器在热路径上</b>：前三个都在"已经失败"的分支里，第四个在
 * "额度争抢失败"的分支里（成功获取额度时不执行任何计数）。所以本类的存在
 * 不改变提交热路径的代价 —— 这一点与 {@link ActorObservation} 的登记表一致。
 *
 * <h2>唯一的例外：{@link #warnSlowSlices()} 会写一个限流标记</h2>
 * 本类名义上是"观测"，但告警要按间隔限流，而"上次告警时间"记在邮箱上
 * （{@link ActorMailbox#tryMarkSlowSliceWarned(long, long)}，CAS 抢占，抢不到就跳过）。
 * 这是刻意的：把限流状态放进本类，就得为每个邮箱维护一张表，而它只服务日志。
 *
 * <h2>并发约定</h2>
 * <ul>
 *   <li>四个计数器都是并发结构（{@code AtomicLong} / {@code LongAdder} / {@code ConcurrentHashMap}），
 *       写入来自提交线程、dispatcher 线程、执行线程，读取来自监控线程与看门狗线程；</li>
 *   <li>{@link #snapshot()} 与 {@link #warnSlowSlices()} 都<b>不加锁、不阻塞</b>：
 *       前者只做若干无锁读，后者只遍历"正在执行"的集合（大小 ≤ 并发窗口，不是全部邮箱）。
 *       看门狗每秒调用一次后者，遍历全部邮箱会随 actor 数放大（2 万 actor 就是每秒 2 万次判定）；</li>
 *   <li>快照是<b>弱一致</b>的：各字段在不同时刻读取，因此可能出现"runningSlices 与 mailboxCount
 *       互相矛盾"的瞬时组合。判据用趋势（在涨/不涨），不要用单次快照的内部一致性。</li>
 * </ul>
 * <p>
 * <b>总开关</b>：只有 {@link #recordTypePermitDenied(ActorMailbox)} 受
 * {@link ActorObservation#ENABLED} 控制（那是"为定模块额度临时加的观测"）；
 * 其余四个是"运行态画像"，不受总开关影响 —— 关掉它们就没法回答"背压发生了吗、
 * 执行器可用吗"。理由与清单见 {@link ActorObservation} 的类注释（那张表是唯一一份）。
 */
public final class ActorRuntimeObservability {
    /**
     * 宿主接口。我不让本类认识 runtime 的窗口/队列/dispatcher，只通过它取只读读数。
     */
    private final ActorRuntimeObservabilityPort host;
    /**
     * 因邮箱满被拒绝的提交数。我用它观测背压：它涨说明下游慢或窗口小。
     */
    private final AtomicLong rejectedSubmissions = new AtomicLong();
    /**
     * 提交 mailbox 给执行器失败的累计次数。我把它与"连续失败"分开：前者看总量，后者看是否要放弃。
     */
    private final AtomicLong scheduleFailures = new AtomicLong();
    /**
     * passivation 失败的累计次数。它涨说明落库在出问题，状态还没安全保存。
     */
    private final AtomicLong passivationFailures = new AtomicLong();
    /**
     * 每个模块"拿不到额度被挡回去"的累计次数。我按模块分开计：这是定额度最精确的信号。
     * <p>
     * 用 {@code LongAdder} 而不是 {@code AtomicLong}：写入点虽然在慢路径，
     * 但同一模块的失败可能由多个线程同时发生（不同 runtime 各自的 dispatcher），
     * 而读取方（周期上报）对"读到略旧的值"完全无所谓。
     */
    private final Map<String, LongAdder> typePermitDenied = new ConcurrentHashMap<>();

    public ActorRuntimeObservability(ActorRuntimeObservabilityPort host) {
        this.host = host;
    }

    /**
     * 记一次"提交被拒"。我在提交失败分支调用它，不给热路径加开销。
     */
    public void onSubmissionRejected() {
        rejectedSubmissions.incrementAndGet();
    }

    /**
     * 记一次"把邮箱交给执行器失败"。我在提交执行器失败分支调用它。
     */
    public void onScheduleFailure() {
        scheduleFailures.incrementAndGet();
    }

    /**
     * 记一次 passivation 失败。我在 passivation 未获批准时调用它。
     */
    public void onPassivationFailure() {
        passivationFailures.incrementAndGet();
    }

    /**
     * 某个模块被额度挡回去的累计次数。我只读、0 表示从未被挡。
     * <p>
     * 语义：只在 {@code ActorMailbox#tryAcquireTypePermit()} 失败时 +1，因此它是
     * "额度不够"的<b>精确</b>证据 —— 比 {@code inFlight} 快照可靠
     * （快照分不清"只是忙"和"被额度限制住"）。
     * <p>
     * 调用方是 {@code ActorManager#typePermitStats()}（只读路径），
     * 所以这里<b>不能</b>顺带创建 runtime 或模块，纯读。
     *
     * @param module 模块名；未出现过拒绝时返回 0
     */
    public long typePermitDenied(String module) {
        LongAdder counter = module == null ? null : typePermitDenied.get(module);
        return counter == null ? 0L : counter.sum();
    }

    /**
     * 记一次"拿不到模块额度"。我只在失败分支 +1：那是精确计数，不是采样。
     * <p>
     * 只在 dispatcher 的失败分支调用（那条路径本来就要 park 1ms 再回队），
     * 成功获取额度的热路径上没有任何额外开销 —— 这是刻意选的：额度争抢本身已经是
     * 慢路径，把计数放这里不会污染吞吐测量。
     * <p>
     * actorId 解析不出来时<b>静默跳过</b>：能走到这个分支的 actorId 一定在提交时已经通过过
     * {@link ActorKey#decode}（否则 {@code runtimeFor} 早就抛了），所以这是不可达分支；
     * 为它抛异常只会把"额度不够"变成一个更难查的崩溃。
     */
    public void recordTypePermitDenied(ActorMailbox mailbox) {
        if (!ActorObservation.ENABLED) {
            // 观测面关闭时我连这个计数都不维护：总开关的语义是"整个观测面一行都不执行"，
            // 而不是"只关掉打日志那部分"。留一半在跑会让"到底关干净了没有"需要逐处确认。
            return;
        }
        ActorKey actorKey = ActorKey.decode(mailbox.actorId());
        if (actorKey == null) {
            return;
        }
        typePermitDenied.computeIfAbsent(actorKey.actorType(), ignored -> new LongAdder()).increment();
    }

    /**
     * 采集本档位的运行态快照。我明确它只读、无锁、弱一致：采样不该反过来影响被测系统。
     * <p>
     * 各字段读取之间不加同步：单次快照的内部矛盾（例如"运行中的时间片数 > 邮箱数"）
     * 是允许的瞬时状态，读的人应该看趋势。加锁换取"自洽的一次快照"不值得 ——
     * 这条路径每秒被监控任务调用，而它读的每一个值本身都是并发结构的安全读。
     */
    public ActorRuntimeStats snapshot() {
        return new ActorRuntimeStats(
                host.lane(),
                host.mailboxCount(),
                host.readyQueueDepth(),
                host.overflowQueueDepth(),
                host.runningSlices().size(),
                rejectedSubmissions.get(),
                scheduleFailures.get(),
                passivationFailures.get(),
                host.recycleStats(),
                host.isShutdown()
        );
    }

    /**
     * 对执行超时的消息时间片告警。我只告警不中断：中断会把业务写操作打断在半途。
     * <p>
     * 只遍历"当前正在执行"的邮箱集合（≤ 并发窗口），而不是全部邮箱：看门狗每秒跑一次，
     * 遍历 mailboxMap 会随 actor 数量放大（2 万 actor 就是每秒 2 万次判定）。
     * <p>
     * 只告警不中断：中断执行线程可能把业务写操作打断在半途（比"卡住"更难排查），
     * 因此这里的目标是"让线上能立刻定位到是哪个 actorId 的消息体不返回"。
     * <p>
     * 每个邮箱的告警按 {@link ActorRuntimeDefaults#SLOW_SLICE_WARN_INTERVAL_MS} 限流
     * （抢占式标记，见 {@link ActorMailbox#tryMarkSlowSliceWarned(long, long)}）——
     * 否则一个卡住的消息每秒都会刷一行，把日志冲掉。
     */
    public void warnSlowSlices() {
        Collection<ActorMailbox> running = host.runningSlices();
        if (running.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (ActorMailbox mailbox : running) {
            warnIfSlow(mailbox, now);
        }
    }

    /**
     * 时间片<b>结束</b>时的补判：若这一片已经超过阈值，也告警一次。
     * <p>
     * <b>为什么需要第二个触发点</b>：看门狗每秒才看一次，而告警只在
     * {@code [阈值, 时间片结束)} 这个窗口里能被观察到。窗口短于一次 tick 的抖动时，
     * 告警就永远发不出来（表现为"偶发失败"，而不是代码错了）。
     * 结束时补判把窗口上界从"下一次 tick"变成"确定会发生的结束点"。
     * <p>
     * 它<b>不能取代</b>看门狗：真正卡住不返回的消息体永远走不到这里，
     * 那正是 {@link #warnSlowSlices()} 存在的主要理由。
     * <p>
     * 与看门狗共用同一份限流标记，所以同一次慢时间片最多告警一次。
     *
     * @param mailbox 刚结束的时间片的邮箱
     * @param nowMillis 结束时刻
     */
    public void onSliceFinished(ActorMailbox mailbox, long nowMillis) {
        warnIfSlow(mailbox, nowMillis);
    }

    /** 两个触发点共用的判定与限流：慢就告警，同一邮箱在限流间隔内只发一次。 */
    private void warnIfSlow(ActorMailbox mailbox, long nowMillis) {
        long startedAt = mailbox.sliceStartedAtMillis();
        if (startedAt <= 0L) {
            return;
        }
        long elapsed = nowMillis - startedAt;
        if (elapsed < ActorRuntimeDefaults.SLOW_SLICE_WARN_MS) {
            return;
        }
        if (!mailbox.tryMarkSlowSliceWarned(nowMillis, ActorRuntimeDefaults.SLOW_SLICE_WARN_INTERVAL_MS)) {
            return;
        }
        ActorLog.defaultLog.warn(
                "<ActorRuntime> slice still running, possible blocking message body, actorId={}, elapsedMs={}",
                mailbox.actorId(), elapsed);
    }
}