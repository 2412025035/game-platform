package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorRecycleStats;
import com.zyd.game.actor.pool.ModuleActorEntry;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * <b>邮箱回收器</b>。我让它只回答三件事："何时扫描""扫哪些""哪些可以摘除"，并且只给框架自己用。
 * <p>
 * <b>为什么从 {@link ActorRuntime} 拆出来</b>：回收是一整套自洽的机制 ——
 * 触发策略（周期 / actor 数 / 资源压力）+ 分段扫描（快照、游标、时间预算）+ 判定与摘除。
 * 它拥有自己的<b>全部状态</b>（定时任务句柄、信号、扫描快照与游标、触发策略运行态），
 * 与调度循环、并发窗口许可、关闭状态机没有共享字段。混在 1700 行的类里，
 * 结果是"读一段回收逻辑要先翻过窗口与派发"。
 * <p>
 * <b>为什么拆出来不破坏封装</b>：与 {@link ActorRuntime} 同包，因此本类仍是
 * {@code package-private}，对外部（业务模块）不可见。见 {@code actor-virtual} 模块的
 * {@code copilot-instructions.md} §四（为什么不拆子包）。
 *
 * <h2>空转保护：没有任何邮箱要求回收时，一次扫描都不做（2026-09-23）</h2>
 * 触发策略里的数量/压力通道会让回收线程<b>照常启动</b>，而"默认策略是 ALWAYS_ALIVE、
 * 触发策略是 HYBRID_ALL"这个组合（= 生产配置）会让它<b>永远空转</b>：
 * <ul>
 *   <li>每个扫描节拍都拍一次 {@code mailboxMap.keySet()} 快照（10 万 actor ≈ 800KB 引用数组），
 *       再逐个判定 —— 而每个邮箱的 {@code canRecycle} 第一行就因策略禁用返回 false；</li>
 *   <li>更贵的是<b>提交热路径</b>：{@link #onResourcePressure()} 在<b>每次提交</b>时被调用，
 *       里面要取当前时间、算两个百分比（两次除法 + 若干 volatile 读）—— 这些计算
 *       全部用来决定"要不要扫描一个永远扫不出东西的集合"。</li>
 * </ul>
 * 所以本类维护一个<b>精确</b>计数 {@link #recyclableMailboxCount}（"要求回收的邮箱有几个"，
 * 由 runtime 在邮箱入索引/摘除时喂进来）：它为 0 时，上面两条路径都在<b>一次 volatile 读</b>
 * 之后返回。计数的误差方向是刻意选过的 —— 只可能"多算"（多扫一轮，无害），
 * 不可能"少算"（那会让可回收的 actor 永远扫不到，表现为内存只涨不降）。
 *
 * <h2>事件触发必须<b>立刻</b>扫，不能只置信号等节拍（2026-09-24）</h2>
 * 数量/压力两条通道原先只做 {@code signalPending.set(true)}，而信号只在<b>下个扫描节拍</b>
 * 被消费 —— 于是它们的实际语义是"最多提前 0 秒"：响应延迟完全由扫描周期决定
 * （生产 {@code mailboxRecyclerCheckMs="-1"} → 30s）。在全量混合模式（生产 {@code recycleTrigger="HYBRID_ALL"}）下更彻底：
 * {@code shouldTriggerOnTick()} 恒为 {@code true}，信号对"要不要扫"没有任何影响，
 * 两条通道成了纯装饰 —— <b>配了但没生效</b>。
 * <p>
 * 现在命中即 {@link #requestImmediateScan()}：置信号 + 往控制面定时池投一个 0 延迟任务。
 * 三条约束保证它不会变成新的压力源：
 * <ul>
 *   <li>只有策略判定命中才投（受各自冷却约束，下限 1s），不是每次提交都投；</li>
 *   <li>只保留一个在途任务（{@link #immediateScanScheduled}）；</li>
 *   <li>任务体与周期扫描走同一条路径，并共用扫描互斥（{@link #scanning}）——
 *       控制面定时池只有 2 个线程，并发扫描会让"快照 + 游标"的推进出错。</li>
 * </ul>
 *
 * <h2>依赖方向</h2>
 * 本类单向依赖 {@link ActorRuntimeMailboxRecyclerPort} 的四件事，都是"回收需要问 runtime 的问题"：
 * <ul>
 *   <li>{@link ActorRuntimeMailboxRecyclerPort#isActive()}：runtime 是否还活着（关闭后不再扫描）；</li>
 *   <li>{@link ActorRuntimeMailboxRecyclerPort#tryRemoveMailbox}：真正摘除（要过邮箱自己的提交锁）；</li>
 *   <li>{@link ActorRuntimeMailboxRecyclerPort#permitUsagePercent()} / {@link ActorRuntimeMailboxRecyclerPort#readyQueueUsagePercent()}：
 *       资源压力触发策略的两个输入。</li>
 * </ul>
 * <b>反向依赖为零</b>：runtime 只调本类的 {@link #startIfNeeded()} /
 * {@link #ensureRunning()} / {@link #neededFor} / {@link #onActorCreated()} /
 * {@link #onResourcePressure()} / {@link #onMailboxCreated(ActorMailbox)} /
 * {@link #onMailboxRetired(ActorMailbox)} / {@link #cancel()}，
 * 不认识扫描游标与信号。
 *
 * <h2>线程与并发约定</h2>
 * <ul>
 *   <li>{@link #recycleOnce()} 运行在<b>控制面共享调度线程</b>上（不是每个 runtime 一个线程），
 *       因此它<b>绝不能</b>在这里执行业务 IO 或阻塞回调 —— 需要回调的走
 *       {@link ActorRuntimeMailboxRecyclerPort#tryRemoveMailbox} 内部的独立派发；</li>
 *   <li>{@link #onActorCreated()} / {@link #onResourcePressure()} 在<b>提交线程</b>上调用，
 *       与扫描线程通过 {@code AtomicBoolean} 信号 + {@code volatile} 字段通信，不加锁；</li>
 *   <li>{@code scanSnapshot} / {@code scanCursor} 的推进被 {@link #scanning} 互斥保护：
 *       控制面定时池有 2 个线程，而"立即扫描"与周期扫描可能并发。
 *       抢不到的那次直接让位（正在跑的那次会继续推进同一轮扫描）。</li>
 * </ul>
 * <p>
 * <b>可丢 / 不可丢</b>：回收是"状态已保存之后"才发生的动作，因此本类的定时任务在关闭时
 * <b>可以直接取消</b>（{@link #cancel()}）—— 丢掉一个扫描周期不会丢状态，
 * 未扫到的邮箱由关闭流程的 passivation 负责。这与"必须消费"消息的语义正相反。
 */
public final class ActorRuntimeMailboxRecycler {

    /**
     * actorId → 邮箱的运行态索引。它由 runtime 拥有，我只使用引用、不改归属。
     */
    private final Map<String, ActorMailbox> mailboxMap;
    /**
     * 扫描周期（毫秒）。我让它同时是周期节拍与"事件触发"的最小粒度，两处共用同一个数。
     */
    private final long checkIntervalMs;
    /**
     * 回收触发策略（runtime 级）。我把它注入而不是写死，好让不同档位用不同触发组合。
     */
    private final ActorRecycleTriggerPolicy triggerPolicy;
    /**
     * 数量 / 压力通道是否启用。我在构造期从策略算一次，运行期只读。
     * <p>
     * 为什么要缓存：这两个判定在<b>提交热路径</b>上（每次提交、每次新建邮箱），
     * 而"通道没启用"时后面那几步都很贵 —— 压力通道要算两个百分比，其中
     * {@code readyQueueUsagePercent()} 会取 {@code LinkedBlockingDeque} 的锁（{@code size()} +
     * {@code remainingCapacity()} 各一次）。缓存后未启用的通道只花一次布尔读。
     * 策略不可变（{@link ActorRecycleTriggerPolicy} 无 setter），所以缓存不会过期。
     */
    private final boolean countTriggerSupported;
    private final boolean pressureTriggerSupported;
    /**
     * runtime 默认生命周期策略。我用它决定构造期要不要起回收线程 —— 不要求回收时连线程都不建。
     */
    private final ActorLifecyclePolicy defaultLifecyclePolicy;
    /**
     * 收尾动作提供者。我把它做成接口而不是直接依赖 runtime：这样扫描线程不必认识整个运行时。
     */
    private final ActorRuntimeMailboxRecyclerPort host;

    /**
     * 触发策略运行态（上次触发时间、上次 actor 数等）。我让策略自己解释这些字段，本类只负责存取。
     */
    private final ActorRecycleTriggerState triggerState = new ActorRecycleTriggerState();
    /**
     * "要求回收的邮箱"当前有几个。我让 runtime 在入索引/摘除时喂进来，好让扫描能空转短路。
     * <p>
     * <b>它只用来短路，不参与"某个 actor 能不能回收"的判定</b>（判定仍在
     * {@code ActorMailbox#canRecycle}）。为什么值得为它多维护一个计数：
     * 触发策略含数量/压力通道时回收线程一定会启动，而"默认 ALWAYS_ALIVE +
     * HYBRID_ALL"（生产配置）下它扫不出任何东西 —— 这个计数为 0 时，
     * 提交热路径与扫描节拍都能在<b>一次 volatile 读</b>之后返回（见类注释的"空转保护"）。
     * <p>
     * 误差方向是刻意选的：{@link #onMailboxRetired(ActorMailbox)} 把下限夹在 0，
     * 所以计数<b>只会偏大</b>（多扫一轮，无害），<b>不会偏小</b>
     * （偏小会让可回收的 actor 永远扫不到，表现为内存只涨不降 —— 那才是事故）。
     */
    private final AtomicInteger recyclableMailboxCount = new AtomicInteger();
    /**
     * 累计"看了多少条"。我按本批条数一次性累加，<b>不是</b>每条 +1：观测不该给扫描加热路径开销。
     * <p>
     * 与 {@link #recyclableMailboxCount} 合起来读才能区分两种"回收没发生"：
     * 计数为 0 且本值为 0 → 回收面根本没启用（生产现状，零开销）；
     * 计数大于 0 而本值在涨、摘除数却为 0 → 扫描在跑但没人满足回收条件
     * （策略太保守，或触发策略在空转）。
     */
    private final LongAdder scannedMailboxes = new LongAdder();
    /**
     * 三条触发通道各<b>请求</b>了多少次扫描。我分开计数，才能回答"是哪条通道让它干的"。
     * <p>
     * 为什么需要它：只有 recyclable/scanned/recycled 三个数时，<b>"哪条通道在动作"无法回答</b> ——
     * 而"配了数量/压力通道却一直是 0 次"正是最常见的静默失效（通道没命中、或信号没送到扫描线程）。
     * 读法见 {@link ActorRecycleStats} 的判据表。
     * <p>
     * 语义是"请求次数"，不是"扫描轮数"：请求可能落在同一轮扫描里（那时它让扫描<b>提前</b>发生），
     * 也可能被扫描互斥挡掉（{@link #scanning}）—— 后者在"请求数在涨、scanned 却不涨"时看得出来。
     * 计数点是"通过互斥、且判定为需要扫描"的那一刻；{@link #triggeredByTick} 只由周期任务累加
     * （立即扫描不冒充周期节拍，否则"周期通道在不在跑"会读错）。
     */
    private final LongAdder triggeredByTick = new LongAdder();
    private final LongAdder triggeredByCount = new LongAdder();
    private final LongAdder triggeredByPressure = new LongAdder();
    /**
     * 是否有"事件触发扫描"待执行。我让提交线程置位、扫描线程取走，避免事件密集时反复排队。
     */
    private final AtomicBoolean signalPending = new AtomicBoolean(false);
    /**
     * "已投递一次立即扫描任务"的互斥标记。我加它是为了事件密集时只保留一个在途任务，
     * 避免把只有 2 个线程的控制面定时池刷满（那会拖住所有 runtime 的周期扫描）。
     */
    private final AtomicBoolean immediateScanScheduled = new AtomicBoolean(false);
    /**
     * 扫描互斥。控制面定时池有 <b>2</b> 个线程，而"立即扫描"与周期扫描可能并发，所以我必须串行化扫描本身，
     * {@code scanSnapshot} + {@code scanCursor} 的推进却要求单线程（见类注释"线程与并发约定"）。
     * 抢不到就直接让位 —— 正在跑的那次会继续推进同一轮扫描。
     */
    private final AtomicBoolean scanning = new AtomicBoolean(false);
    /**
     * "正在启动"的互斥标记。我加它是为了避免并发创建多个周期任务（那会让扫描频率翻倍）。
     */
    private final AtomicBoolean starting = new AtomicBoolean(false);
    /**
     * 周期任务句柄。我用 {@code null} 表示回收线程未启动，判断只有一处。
     * <p>
     * <b>它同时是"是否已启动"的判据</b>（提交路径的快速短路、以及"按需启动"的幂等条件），
     * 所以只在 {@link #start()} 里赋值、{@link #cancel()} 里清空。
     */
    private volatile Future<?> future;
    /**
     * 回收扫描快照（分段扫描用）。我用 null 表示当前没有进行中的扫描，避免多轮扫描互相踩游标。
     * <p>
     * 仅存储 actorId 以持有快照，扫描时从 {@code mailboxMap} 实时查找，
     * 避免长期持有 Map.Entry 引用导致已移除的 mailbox 无法 GC。
     */
    private volatile List<String> scanSnapshot;
    /**
     * 回收扫描当前游标位置。我让它跨节拍保留，分段扫描才能从上次的位置继续。
     */
    private volatile int scanCursor;

    public ActorRuntimeMailboxRecycler(Map<String, ActorMailbox> mailboxMap,
                                ActorRuntimeSettings settings,
                                ActorRuntimeMailboxRecyclerPort host) {
        this.mailboxMap = mailboxMap;
        this.checkIntervalMs = settings.mailboxRecyclerCheckMs();
        this.triggerPolicy = settings.recycleTriggerPolicy();
        this.defaultLifecyclePolicy = settings.defaultLifecyclePolicy();
        this.countTriggerSupported = triggerPolicy.supportsCountTrigger();
        this.pressureTriggerSupported = triggerPolicy.supportsResourcePressureTrigger();
        this.host = host;
    }

    /**
     * 构造期决定是否注册周期任务。我按"runtime 默认策略 + 触发策略"两条判据一起算，缺一不可。
     * <p>
     * 这只是<b>初始</b>判定：生命周期策略是按 actor 可覆盖的，所以运行期还有
     * {@link #ensureRunning()} 这条补启动路径（见该方法注释）。
     */
    public void startIfNeeded() {
        if (shouldStartAtConstruction()) {
            // 我按"启用了回收策略或数量/压力触发"来注册周期任务；否则完全不创建定时任务。
            start();
        }
    }

    /**
     * 是否已有回收线程在跑。我把它做成只读判断，供用例与日志确认"回收到底启没启动"。
     */
    boolean started() {
        return future != null;
    }

    /**
     * 该邮箱是否"需要一个回收线程"。我按"它自己要求回收，或触发策略含数量/压力通道"来判，
     * （这两类触发依赖提交路径打信号 → 没有线程就没人处理信号）。
     */
    public boolean neededFor(ActorMailbox mailbox) {
        return mailbox.wantsRecycling()
                || countTriggerSupported
                || pressureTriggerSupported;
    }

    /**
     * 按需启动回收线程。我让它幂等：重复调用不会多起一个周期任务。
     * <p>
     * 为什么必须有这条路径：构造期的 {@link #shouldStartAtConstruction()} 只能看到
     * "runtime 默认策略 + 触发策略"。而生命周期策略是<b>按 actor 可覆盖</b>的
     * （{@code ModuleActorEntry#mailboxLifecyclePolicyOf}），若默认是 {@code ALWAYS_ALIVE}
     * 且触发策略没有数量/压力通道，则"某个 actor 要求空闲回收"这件事在构造期根本不可见 ——
     * 只按构造期判定会让该覆盖静默失效（邮箱永不回收）。
     */
    public void ensureRunning() {
        if (future != null || !host.isActive()) {
            return;
        }
        if (!starting.compareAndSet(false, true)) {
            return;
        }
        try {
            if (future == null && host.isActive()) {
                start();
                ActorLog.defaultLog.info(
                        "<ActorRuntime> recycler started on demand, checkIntervalMs={}", checkIntervalMs);
            }
        } finally {
            starting.set(false);
        }
    }

    /**
     * 新建 actor 后尝试触发一次扫描。我在这里问策略"数量通道要不要扫"，而不是无条件扫。
     * <p>
     * 时序：<b>先判"数量通道是否启用"</b>（静态属性，一次布尔读）→ 空转短路（没有任何邮箱要求回收
     * 就直接返回）→ 查当前 actor 数 → 交给策略判定 → 命中后计数并请求<b>立即</b>扫描。
     * <p>
     * 为什么能力判定放在最前：本方法在<b>每次新建邮箱</b>时调用，而 {@code mailboxMap.size()}
     * 与策略判定都要花代价，这些代价在"通道根本没启用"时全是白付的
     * （这是"参数在能力判定之前求值"的经典写法陷阱，2026-09-24 修正）。
     */
    public void onActorCreated() {
        if (!countTriggerSupported) {
            return;
        }
        if (recyclableMailboxCount.get() == 0) {
            return;
        }
        if (future == null) {
            return;
        }
        long now = System.currentTimeMillis();
        long actorCount = mailboxMap.size();
        if (!triggerPolicy.shouldTriggerOnActorCreated(now, actorCount, triggerState)) {
            return;
        }
        triggeredByCount.increment();
        requestImmediateScan();
        ActorLog.defaultLog.debug(
                "<ActorRuntime> trigger recycle by actor-created policy, actorCount={}",
                actorCount
        );
    }

    /**
     * 提交后尝试触发一次扫描。我让压力通道只在"窗口/队列吃紧"时才真的扫，平时只花一次 volatile 读。
     * <p>
     * 资源压力判定维度：并发许可使用率、ready 队列占用率。
     * <p>
     * <b>这是回收机制里唯一落在提交热路径上的判定</b>（每次提交一次），所以顺序是刻意排的：
     * <ol>
     *   <li><b>能力判定最前</b>：压力通道没启用时连百分比都不算 —— 而算它们要取
     *       {@code LinkedBlockingDeque} 的锁（{@code size()} + {@code remainingCapacity()}），
     *       也就是"回收判定本身去抢派发队列的锁"，与"回收不该给系统加压力"正相反；</li>
     *   <li>空转短路：没有任何邮箱要求回收时，一次 volatile 读之后返回（2026-09-23 引入）；</li>
     *   <li>最后才取时间、算两个百分比。</li>
     * </ol>
     */
    public void onResourcePressure() {
        if (!pressureTriggerSupported) {
            return;
        }
        if (recyclableMailboxCount.get() == 0) {
            return;
        }
        if (future == null) {
            return;
        }
        long now = System.currentTimeMillis();
        int permitUsagePercent = host.permitUsagePercent();
        int readyQueueUsagePercent = host.readyQueueUsagePercent();
        if (!triggerPolicy.shouldTriggerOnResourcePressure(
                now,
                permitUsagePercent,
                readyQueueUsagePercent,
                triggerState
        )) {
            return;
        }
        triggeredByPressure.increment();
        requestImmediateScan();
        ActorLog.defaultLog.debug(
                "<ActorRuntime> trigger recycle by resource pressure, permitUsage={}%, readyUsage={}% ",
                permitUsagePercent, readyQueueUsagePercent
        );
    }

    /**
     * 请求一次<b>立即</b>扫描（事件触发通道专用）。我置信号并投一个 0 延迟任务，而不是等下个节拍。
     * <p>
     * <b>为什么不能只置信号</b>（2026-09-23 之前就是这样）：信号只在<b>下个扫描节拍</b>被消费，
     * 于是"数量/压力触发"的实际语义是"最多提前 0 秒"，响应延迟完全由扫描周期决定 ——
     * 生产配置 {@code mailboxRecyclerCheckMs="-1"}（→30s）下，压力触发想缓解的正是"当下吃紧"，
     * 却要等 30s。更糟的是全量混合模式下 {@code shouldTriggerOnTick()} 恒为 true，
     * 信号对"要不要扫"没有任何影响，两条通道成了纯装饰。
     * <p>
     * 成本控制：只保留<b>一个在途任务</b>（{@link #immediateScanScheduled}），
     * 且只有策略判定命中（受各自冷却约束，下限 1s）才会走到这里 —— 不是每次提交都投。
     * 投递被拒（控制面已关闭）时退回"下个节拍"：信号已经置位，不抛给提交线程。
     */
    private void requestImmediateScan() {
        signalPending.set(true);
        if (!immediateScanScheduled.compareAndSet(false, true)) {
            return;
        }
        try {
            ActorControlPlane.scheduler().schedule(this::runImmediateScan, 0L, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            immediateScanScheduled.set(false);
            ActorLog.defaultLog.debug(
                    "<ActorRuntime> immediate recycle scan rejected, fallback to next tick", e);
        }
    }

    /**
     * 立即扫描任务体。我清掉在途标记后走与周期扫描同一条路径，让判定/互斥/短路完全复用，
     * 只是不参与"周期节拍"计数）。
     */
    private void runImmediateScan() {
        immediateScanScheduled.set(false);
        recycleOnce(false);
    }

    /**
     * 邮箱进入索引后的登记。我让 runtime 在 {@code putIfAbsent} 成功后调用一次，保证只登记一次。
     * <p>
     * 只登记"要求回收"的邮箱：{@code ALWAYS_ALIVE} 的邮箱永远不会被回收，
     * 把它们算进去只会让短路失效 —— 而那正是要避免的。
     */
    public void onMailboxCreated(ActorMailbox mailbox) {
        if (mailbox.wantsRecycling()) {
            recyclableMailboxCount.incrementAndGet();
        }
    }

    /**
     * 邮箱被摘除后的登记。我让 runtime 在标记 retired 时调用一次，好让"要求回收的邮箱数"保持精确。
     * <p>
     * 下限夹在 0：与"可回收的 actor 永远扫不到"（内存只涨不降）相比，
     * "多算一个导致多扫一轮"是无害的，所以这里让误差只朝安全方向偏。
     */
    public void onMailboxRetired(ActorMailbox mailbox) {
        if (!mailbox.wantsRecycling()) {
            return;
        }
        recyclableMailboxCount.updateAndGet(current -> current > 0 ? current - 1 : 0);
    }

    /**
     * 当前"要求回收的邮箱"个数。我用 0 表示回收面没有工作可做 —— 这是空转短路的依据。
     */
    public int recyclableMailboxCount() {
        return recyclableMailboxCount.get();
    }

    /**
     * 累计已扫描条数。我提醒读法见 {@link #scannedMailboxes}：它是累计值，不是"本轮扫了多少"。
     */
    public long scannedMailboxes() {
        return scannedMailboxes.sum();
    }

    /**
     * 周期节拍请求扫描的次数。我单独计数，才能分清"是节拍在扫"还是"事件通道在扫"。
     */
    public long triggeredByTick() {
        return triggeredByTick.sum();
    }

    /**
     * 数量通道请求扫描的次数。同上：三条通道各自一个计数。
     */
    public long triggeredByCount() {
        return triggeredByCount.sum();
    }

    /**
     * 压力通道请求扫描的次数。我把它与节拍分开，避免把压力触发误读成周期扫描。
     */
    public long triggeredByPressure() {
        return triggeredByPressure.sum();
    }

    /**
     * 取消周期任务。我在关闭收尾里调它：关服后不该再有扫描节拍。
     * <p>
     * 可以安全取消：回收只处理"状态已保存"的邮箱，丢掉一个扫描周期不丢状态
     * （未扫到的邮箱由关闭流程的 passivation 负责）。
     */
    public void cancel() {
        Future<?> scheduled = future;
        if (scheduled != null) {
            scheduled.cancel(true);
        }
        // 我同步清掉句柄：它与"是否已启动"的判据同源（见字段注释），留着旧句柄会让 started() 误报已启动。
        future = null;
    }

    /**
     * 扫描条目数的自适应计算。我让小 N 不细分、大 N 按"目标整轮耗时"放大批量，
     * <p>
     * 抽成静态纯函数是为了能直接断言边界（见 {@code ActorRuntimeMaintenanceTest}）——
     * 它决定"一轮扫多少"，算错了的表现是"扫描跟不上 actor 增长"或"一个周期扫太久"，
     * 都属于难复现的慢问题。
     *
     * @param actorCount      当前 actor 数
     * @param intervalMs      扫描周期
     * @param configuredBatch 配置的批量下限
     */
    static int resolveScanBatch(int actorCount, long intervalMs, int configuredBatch) {
        int lowerBound = Math.max(1, configuredBatch);
        if (actorCount <= lowerBound) {
            // 小 N 我不细分；但批量不得超过 N（否则"本轮扫了多少"的语义会失真）。
            return Math.max(1, Math.min(actorCount, lowerBound));
        }
        long interval = Math.max(1L, intervalMs);
        long adaptive = (actorCount * interval + ActorRuntimeDefaults.RECYCLE_SCAN_TARGET_FULL_PASS_MS - 1)
                / ActorRuntimeDefaults.RECYCLE_SCAN_TARGET_FULL_PASS_MS;
        long resolved = Math.max(lowerBound, adaptive);
        return (int) Math.min(actorCount, resolved);
    }

    /**
     * 构造期判据。我按"默认策略启用回收，或触发策略含数量/压力通道"来判，任一成立就起线程。
     */
    private boolean shouldStartAtConstruction() {
        return defaultLifecyclePolicy.isRecycleEnabled()
                || countTriggerSupported
                || pressureTriggerSupported;
    }

    /**
     * 注册周期任务。我让它只做调度注册、不改扫描语义，语义全在扫描入口里。
     */
    private void start() {
        future = ActorControlPlane.scheduler().scheduleWithFixedDelay(
                this::recycleOnce,
                checkIntervalMs,
                checkIntervalMs,
                TimeUnit.MILLISECONDS
        );
    }

    /**
     * 回收扫描的单次节拍。它由控制面定时器按 {@code checkIntervalMs} 调用，我让它自身不休眠。
     * <p>
     * 时序：
     * <ol>
     *   <li><b>扫描互斥</b>：抢不到就直接返回 —— 控制面定时池有 2 个线程，
     *       "立即扫描"任务（事件触发）与周期扫描可能并发，而快照+游标的推进要求单线程；</li>
     *   <li>关闭态直接清理扫描状态并返回；</li>
     *   <li><b>空转短路</b>：没有任何邮箱要求回收时直接返回 —— 连 {@code mailboxMap.keySet()}
     *       的快照都不拍（10 万 actor 就是 10 万个引用的数组）。这一条让"默认 ALWAYS_ALIVE +
     *       数量/压力触发"这个组合的扫描代价降到一次 volatile 读；</li>
     *   <li>取走"事件触发"信号（提交线程设置），并询问策略是否命中周期触发
     *       （周期命中时给 {@link #triggeredByTick} 计数）；</li>
     *   <li>命中触发、或上一轮分段扫描尚未走完时，继续扫描；</li>
     *   <li>实际扫描与回收交给 {@link #recycleIdleMailboxes(long, boolean)}。</li>
     * </ol>
     * 异常路径：单次扫描异常只记日志，不让回收线程退出。
     */
    private void recycleOnce() {
        recycleOnce(true);
    }

    /**
     * 扫描节拍的实现。我把"要不要扫"的判断放前面，让空转时连快照都不取。
     *
     * @param periodic true = 由周期任务调用（此时才允许"周期节拍"计数）；
     *                 false = 由 {@link #runImmediateScan()} 调用（事件触发的立即扫描）
     */
    private void recycleOnce(boolean periodic) {
        if (!scanning.compareAndSet(false, true)) {
            return;
        }
        try {
            if (!host.isActive()) {
                scanSnapshot = null;
                scanCursor = 0;
                return;
            }
            if (recyclableMailboxCount.get() == 0) {
                // 没有可回收对象时，我丢掉上一轮的残留游标（内容已无意义），本轮不做任何扫描。
                scanSnapshot = null;
                scanCursor = 0;
                return;
            }
            boolean eventTriggered = signalPending.getAndSet(false);
            boolean tickTriggered = periodic && triggerPolicy.shouldTriggerOnTick();
            if (tickTriggered) {
                triggeredByTick.increment();
            }
            boolean shouldTrigger = eventTriggered || tickTriggered;
            boolean hasOngoingScan = scanSnapshot != null && scanCursor < scanSnapshot.size();
            if (shouldTrigger || hasOngoingScan) {
                recycleIdleMailboxes(System.currentTimeMillis(), shouldTrigger);
            }
        } catch (Throwable t) {
            ActorLog.defaultLog.error("<ActorRuntime> mailbox recycler failure", t);
        } finally {
            scanning.set(false);
        }
    }

    /**
     * 分段扫描并回收满足策略的邮箱。我按时间预算分批，超预算就让出控制线程、下个周期继续。
     * <p>
     * 时序：
     * <ul>
     *   <li>需要新开一轮时，先对当前 keySet 拍快照（只存 actorId，不持有 mailbox 引用）；</li>
     *   <li>每轮处理的条目数 = {@link #resolveScanBatch(int, long, int)}（<b>随 actor 数自适应</b>），
     *       且受 {@link ActorRuntimeDefaults#RECYCLE_SCAN_TIME_BUDGET_MS} 时间预算约束
     *       （扫到预算用完就停，光标留在原处，下个周期继续）；</li>
     *   <li>每个候选都从映射重新读取 mailbox（可能已被并发摘除），再交给
     *       {@link #recycleIfEligible(String, ActorMailbox, long)} 完成"判定 + 摘除"；</li>
     *   <li>快照走完后清空游标，下一轮重新拍快照。</li>
     * </ul>
     * 异常路径：生命周期策略的异常在 {@code ActorMailbox#canRecycle} 内部处理；
     * 此处只做流程控制。
     */
    private void recycleIdleMailboxes(long now, boolean newTrigger) {
        if (scanSnapshot == null || scanCursor >= scanSnapshot.size()) {
            if (!newTrigger) {
                return;
            }
            scanSnapshot = new ArrayList<>(mailboxMap.keySet());
            scanCursor = 0;
        }
        int batchSize = resolveScanBatch(
                scanSnapshot.size(),
                checkIntervalMs,
                ActorRuntimeDefaults.RECYCLE_SCAN_BATCH_SIZE
        );
        int batchEnd = Math.min(scanCursor + batchSize, scanSnapshot.size());
        long budgetDeadline = System.nanoTime()
                + TimeUnit.MILLISECONDS.toNanos(ActorRuntimeDefaults.RECYCLE_SCAN_TIME_BUDGET_MS);
        int start = scanCursor;
        int index = scanCursor;
        for (; index < batchEnd; index++) {
            final String actorId = scanSnapshot.get(index);
            if (actorId != null) {
                ActorMailbox mailbox = mailboxMap.get(actorId);
                if (mailbox != null) {
                    // 我要求判定与摘除同 submit 路径互斥：否则提交可能落进已被摘除的邮箱。
                    recycleIfEligible(actorId, mailbox, now);
                }
            }
            if (System.nanoTime() >= budgetDeadline) {
                // 时间预算用尽时我让出控制线程，余下条目下个周期继续（分段扫描天然可中断）。
                index++;
                break;
            }
        }
        scanCursor = index;
        // 按"本批实际看过多少条"一次性累加（不是每条 +1，也不预先按 batchEnd 记满）：
        // 时间预算中途打断时，未看的条目要留到下一轮计，否则会被重复计入。
        scannedMailboxes.add(index - start);
        if (scanCursor >= scanSnapshot.size()) {
            scanSnapshot = null;
            scanCursor = 0;
        }
    }

    /**
     * 回收扫描入口。我在这里决定"直接摘除"还是"先走 passivation"，两条路都汇到同一个摘除出口。
     * <p>
     * 有状态 actor（{@code actor != null}）先发起一次 passivation 请求，由 actor 在自己的串行上下文中
     * 决定是否可以销毁；回收线程在这里只做 O(1) 的投递，绝不执行任何业务 IO。
     * 无状态 actor（未持有实例）直接走 {@link ActorRuntimeMailboxRecyclerPort#tryRemoveMailbox}。
     *
     * @return true 表示本次已摘除
     */
    private boolean recycleIfEligible(String actorId, ActorMailbox mailbox, long nowMillis) {
        if (mailbox.hasActor()) {
            mailbox.requestPassivation(nowMillis);
            return false;
        }
        return host.tryRemoveMailbox(mailbox, nowMillis);
    }
}
