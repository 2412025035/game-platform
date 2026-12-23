package com.zyd.game.actor.internal;

import com.zyd.game.actor.ActorAction;
import com.zyd.game.actor.ActorFactory;
import com.zyd.game.actor.ActorLifecyclePolicy;
import com.zyd.game.actor.ActorLog;
import com.zyd.game.actor.ActorMailboxConfig;
import com.zyd.game.actor.ActorMailboxConfigResolver;
import com.zyd.game.actor.ActorMessage;
import com.zyd.game.actor.ActorQuery;
import com.zyd.game.actor.ActorRecycleStats;
import com.zyd.game.actor.ActorLane;
import com.zyd.game.actor.ActorScope;
import com.zyd.game.actor.ActorRuntimeStats;
import com.zyd.game.actor.ActorShutdownDisposition;
import com.zyd.game.actor.ActorTask;
import com.zyd.game.actor.ManagedActor;
import com.zyd.game.actor.ActorTypeEntry;
import com.zyd.game.actor.StatefulActorTypeEntry;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 公共 actor 调度器。我把它做成<b>包内实现</b>：业务只能经 ActorTypeEntry 提交，绕不过模块契约。
 * <p>
 * 业务侧不要直接使用本类：对外入口是 {@link ActorTypeEntry}（模块入口模板）、
 * {@link StatefulActorTypeEntry}（有状态入口）与 {@link ManagedActor}（有状态 actor 基类）。
 * 本类与 {@link ActorMailbox} 是这套门面的实现细节，改动不保证兼容。
 * <p>
 * 实现 {@link AutoCloseable} 的原因与使用禁忌见 {@link #close()}（一句话：它持有线程/定时任务，
 * 但关闭不可逆且可能阻塞到默认超时，生产要用 {@code shutdownGracefully(timeout)}）。
 * <p>
 * 核心保证：<b>同一 actorId 内串行执行，跨 actor 并行执行</b>。
 * <p>
 * 运行时由三段组成：
 * 1) 提交段（业务线程）：把消息入队到目标 mailbox 并请求调度，不执行消息体；
 * 2) 调度段（每个 runtime 一个 dispatcher 线程）：从 ready 队列取出 mailbox，拿到并发许可后交给虚拟线程；
 * 3) 执行段（虚拟线程）：按时间片串行消费该 mailbox 的消息，终于释放许可并按需重新调度。
 * <p>
 * 关键参数（全部来自 {@link ActorRuntimeSettings}）：
 * - 并发窗口 {@code maxConcurrentTasks}：同时在跑的 mailbox 上限，未显式配置时按核数推导（见 {@link ActorRuntimeFactory}）；
 * - 时间片 {@code maxMessagesPerSchedule}：单个 mailbox 一次调度最多消费多少条消息；
 * - 邮箱容量 {@code mailboxCapacity}：单 actor 有界队列，写满即拒绝提交（背压）；
 * - ready 队列容量：跨 actor 待调度 mailbox 上限，写满时进入溢出队列，由 dispatcher 回填，不丢消息。
 * <p>
 * 生命周期管理采用两层：
 * - {@link ActorLifecyclePolicy}（actor 级）：判定“某个 actor 是否可回收”；
 * - {@link ActorRecycleTriggerPolicy}（runtime 级）：决定“何时发起一次回收扫描”。
 * <p>
 * 关闭语义：{@link #shutdownGracefully(long)} 先停止接收新消息，再丢弃"可丢弃"的消息、
 * <b>给有状态 actor 最后一次 passivation</b>、排空"必须消费"的消息，最后强制收敛
 * （回调 onDestroy + 清空邮箱索引）。各步骤的取舍见 {@link ActorShutdownDisposition} 与该方法自身。
 */
public class ActorRuntime implements AutoCloseable, ActorMailboxInventoryPort, ActorRuntimeMailboxRecyclerPort,
        ActorRuntimeObservabilityPort {
    /**
     * 每个 runtime 独占的 dispatcher 执行器（单线程）。我让它独占：多个 runtime 抢同一批控制线程会造成调度饥饿。
     * <p>
     * 队列容量固定为 1 且使用 AbortPolicy：dispatcher 只允许有一个待执行任务，
     * 并发重复提交由 {@code dispatcherSubmitting} 提前拦截，此处仅作最后一道防线。
     */
    private final ExecutorService dispatcherExecutor = new ThreadPoolExecutor(
            1,
            1,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(1),
            ActorControlPlane.newDispatcherThreadFactory(),
            new ThreadPoolExecutor.AbortPolicy()
    );
    /**
     * 跨 actor 并发许可控制器。我用它把"同时在跑的 mailbox 数"钉在窗口内。
     */
    private final Semaphore permits;
    /**
     * 允许并发执行 mailbox 的上限。我按"同时在跑的 mailbox 数"定义它，不是"线程数"。
     */
    private final int maxConcurrentTasks;
    /**
     * 单个 mailbox 每次调度的时间片。我加它是为了让热点 actor 不能长时间霸占窗口名额。
     */
    private final int maxMessagesPerSchedule;
    /**
     * actorId → mailbox 的运行态映射。我用 ConcurrentHashMap：提交路径要无锁读。
     */
    private final Map<String, ActorMailbox> mailboxMap = new ConcurrentHashMap<>();
    /**
     * 中央 ready 队列。我给它有界容量：它是跨 actor 调度的背压闸门。
     */
    private final LinkedBlockingDeque<ActorMailbox> readyMailboxes;
    /**
     * 溢出队列。我加它是因为 ready 队列满时不能丢 mailbox —— 丢了就是丢消息。
     * <p>
     * 回填时从此队列 O(1) 取出，既不做全量扫描，也不设置 mailbox 总数门槛，
     * 避免溢出邮箱被长期搁置导致该 actor 的消息永久滞留。
     */
    private final Queue<ActorMailbox> overflowMailboxes = new ConcurrentLinkedQueue<>();
    /**
     * 单个 actor 邮箱的最大消息数。我用它做背压：满了就拒绝提交，而不是无限排队。
     */
    private final int mailboxCapacity;
    /**
     * 兜底的默认生命周期策略。我留一个默认值，避免"没配策略"时行为不确定。
     */
    private final ActorLifecyclePolicy defaultLifecyclePolicy;
    /**
     * 是否继续接收新消息。我在关闭第一阶段先置 false：这样新提交会立刻失败，而不是排进一个要关的队列。
     */
    private final AtomicBoolean accepting = new AtomicBoolean(true);
    /**
     * runtime 是否仍处于可运行状态。我用它让回收器与观测面判断"还要不要干活"。
     */
    private final AtomicBoolean active = new AtomicBoolean(true);
    /**
     * 关闭流程的幂等标记。我用 CAS 保证关闭只执行一次，重复调用不会重跑一遍收尾。
     */
    private final AtomicBoolean shutdownStarted = new AtomicBoolean(false);
    /**
     * 正在执行中的"必须消费"消息数量。我用它判断关闭时是否已经排空。
     */
    private final AtomicLong mustConsumeInFlight = new AtomicLong(0L);
    /**
     * 当前 dispatcher 线程引用。我用它做可见性判断与关闭时的中断控制。
     */
    private final AtomicReference<Thread> dispatcherThreadRef = new AtomicReference<>();
    /**
     * dispatcher 提交任务的 future 引用。我保留它，好让看门狗能发现"提交了但没跑"。
     */
    private final AtomicReference<Future<?>> dispatcherFutureRef = new AtomicReference<>();
    /**
     * dispatcher 提交中的互斥标记。我加它是为了避免并发重复提交（那会让两个 dispatcher 抢同一个队列）。
     */
    private final AtomicBoolean dispatcherSubmitting = new AtomicBoolean(false);
    /**
     * dispatcher 自愈定时任务句柄。我留着句柄，关闭时才能取消它。
     * <p>
     * 它<b>只做自愈</b>：慢时间片告警已搬到进程级 ticker（见
     * {@link ActorControlPlane#watchdogTicker()}），两者不再共用一个节拍。
     */
    private final Future<?> dispatcherWatchdogFuture;
    /**
     * 慢时间片告警在进程级 ticker 里的注销句柄。我留着它，关闭时才能把本 runtime 摘出去。
     */
    private final Runnable watchdogRegistration;
    /**
     * dispatcher 连续提交失败的计数（成功一次即清零）。我用它避免执行器不可用时高频自旋。
     */
    private final AtomicInteger scheduleFailureStreak = new AtomicInteger(0);
    /**
     * mailbox 执行器。做成字段而不是直接引静态常量：这条路径是"执行器不可用"时唯一能观察到的地方，
     * 单测需要能替换它以覆盖失败收尾的两种情形（{@code RuntimeException} 与 {@code Error}）。
     */
    private final ExecutorService mailboxExecutor;
    /**
     * 正在执行时间片的邮箱集合（大小 ≤ 并发窗口）。我用它给看门狗找出"卡住的消息体"。
     * <p>
     * 用途：看门狗只遍历这个集合就能发现"消息体卡住不返回"的 actor，避免每秒全量遍历 mailboxMap。
     * <p>
     * 它同时是 {@link ActorRuntimeObservabilityPort#runningSlices()} 的返回物（观测面自己取 size
     * 与遍历）—— 这是本类给观测面提供的 7 个读数之一。
     * <p>
     * <b>试过删除并回滚（2026-11-10，负结果）</b>：JFR 采样里
     * {@code ConcurrentHashMap$KeySetView.add} + {@code addCount} 合计约 16% 样本，
     * 于是改成"由 {@code sliceStartedAtMillis} 现算、不维护集合"。<b>实测没有收益</b>
     * （{@code ActorThroughputBench}，4 驱动 / 256 actor / 窗口 384 / 5s × 3 次）：
     * spread 1 245 182 → 1 198 664（−3.7%）、single 1 980 478 → 1 874 495（−5.4%），
     * 都在重复极差内、方向还偏负。结论：<b>采样占比不等于关键路径</b> ——
     * 样本按 CPU 时间分布，而这里的瓶颈是虚拟线程调度（见 {@code ActorThroughputBench} 的读法）。
     * 现算版本还会让 {@code stats()} 从 O(1) 变成 O(邮箱数)，所以保持原样。
     */
    private final Set<ActorMailbox> runningSlices = ConcurrentHashMap.newKeySet();    /**
     * 因策略判定通过而被摘除的邮箱累计数。我只统计"策略放行"的摘除，别把模块卸载也算进去。
     * <p>
     * 与 {@code recycler.scannedMailboxes()} 合起来读：扫描在涨而这个计数不动，
     * 说明扫描在跑但没人满足回收条件（策略太保守，或触发策略在空转）。
     * 它<b>不含</b>模块卸载 / 强制丢弃的摘除（那两条走
     * {@code tryRemoveMailbox(..., ignoreLifecyclePolicy=true)}，与"回收"不是一回事）。
     * <p>
     * <b>它为什么留在本类、没有跟着其它计数器搬进 {@link ActorRuntimeObservability}</b>：
     * 它是回收语义的一部分（"因策略判定通过而摘除"），与回收器的读数一起构成
     * {@link ActorRecycleStats}；搬进观测面会让"谁拥有回收面状态"出现两个答案。
     * 观测面通过 {@link ActorRuntimeObservabilityPort#recycleStats()} 拿组装好的结果。
     */
    private final LongAdder recycledMailboxes = new LongAdder();
    /**
     * 本 runtime 的 lane。带进观测快照，好让监控能定位「这个数来自哪个 lane」。
     */
    private final ActorLane lane;
    /**
     * 归属域索引：{@code scope → actorIds}。只在邮箱创建成功时登记、在摘除时注销。
     * <p>
     * 单点维护：登记在 {@link #acquireMailbox} 的 {@code putIfAbsent} 成功分支；
     * 注销在 {@link #onMailboxRetired}（所有摘除路径的唯一出口，见 {@link ActorMailbox#markRetired()}）。
     */
    private final ActorScopeIndex scopeIndex = new ActorScopeIndex();
    /**
     * 归属域解析器。创建邮箱时调用一次，之后不再查询。
     * <p>
     * 默认返回 {@code null}（不参与归属域）；由 {@code ActorManager} 在装配时指向
     * {@link TypeRegistry#resolveScope(String)}。
     */
    private volatile Function<String, ActorScope> scopeResolver = actorId -> null;
    /**
     * 当前窗口大小（可被自动扩容调大）。{@link #permits} 的许可数与它保持一致：
     * 扩容走 {@code permits.release(delta)}，收缩不存在（缩会让已持许可的执行体超发）。
     * <p>
     * 为什么用 AtomicInteger 而不是 int：扩容由周期上报线程触发，读取（统计/占用率）在任意线程。
     */
    private final AtomicInteger currentWindow;
    /**
     * 邮箱清单。我把"按 actorId / 模块前缀查询与摘除"收在它里面，避免各处自己遍历 Map。
     * <p>
     * 拆出去的理由见 {@link ActorMailboxInventory}：这些操作只共享"邮箱索引"这一小块上下文，
     * 与调度循环、窗口许可、回收定时任务无关。本类通过实现
     * {@link ActorMailboxInventoryPort} 把"摘除收尾"这三件事提供回去，
     * 所以"索引归谁所有"仍然只有一个答案。
     */
    private final ActorMailboxInventory mailboxInventory;
    /**
     * 邮箱回收器。我把触发策略、分段扫描、判定摘除都放进去，让 runtime 只负责编排。
     * <p>
     * 拆出去的理由见 {@link ActorRuntimeMailboxRecycler}：它拥有自己的<b>全部</b>状态
     * （定时任务句柄、触发信号、扫描快照与游标、策略运行态），与调度/窗口/关闭没有共享字段。
     * 本类通过实现 {@link ActorRuntimeMailboxRecyclerPort} 把"摘除"与两个压力输入提供回去。
     */
    private final ActorRuntimeMailboxRecycler recycler;
    /**
     * 观测面。我让它只碰计数器，与调度/窗口/关闭零共享状态。
     * <p>
     * 拆出去的理由见 {@link ActorRuntimeObservability}：按项目既有判据逐个候选过一遍后，
     * 它是唯一"只碰计数器"的簇 —— 每个计数只被 1~2 个方法引用、彼此不构成不变量；
     * 而本类其余部分（窗口、两条队列、dispatcher 自愈、关闭编排）的状态被多条路径共享，
     * 拆分只会把不变量切碎。
     * <p>
     * 本类通过实现 {@link ActorRuntimeObservabilityPort}（<b>7 个成员</b>）把只读读数提供回去；
     * <b>{@code recycledMailboxes} 刻意留在本类</b>（它是回收面状态，不是观测计数），
     * 由 {@link #recycleStats()} 组装后交给观测面。
     */
    private final ActorRuntimeObservability observability;
    /**
     * mailbox 参数解析器。我只在首次创建邮箱时调用一次，之后的提交不再问它。
     */
    private volatile ActorMailboxConfigResolver mailboxConfigResolver = ActorMailboxConfigResolver.DEFAULT;

    /**
     * 用不可变参数集构造 runtime。我把它做成唯一构造入口，避免 13 参构造传错位置。
     * <p>
     * 所有阈值都已由 {@link ActorRuntimeSettings} 收敛，这里只做"装配 + 启动控制面定时任务"，
     * 不再重复做参数归一化 —— 参数校验只有一处，避免"改了 settings 却漏改 ctor"。
     */
    private ActorRuntime(ActorLane lane, ActorRuntimeSettings settings, ExecutorService mailboxExecutor) {
        this.lane = lane == null ? ActorLane.NORMAL : lane;
        this.permits = new Semaphore(settings.maxConcurrentTasks());
        this.maxConcurrentTasks = settings.maxConcurrentTasks();
        this.currentWindow = new AtomicInteger(settings.maxConcurrentTasks());
        this.maxMessagesPerSchedule = settings.maxMessagesPerSchedule();
        this.readyMailboxes = new LinkedBlockingDeque<>(settings.readyQueueCapacity());
        this.mailboxCapacity = settings.mailboxCapacity();
        this.defaultLifecyclePolicy = settings.defaultLifecyclePolicy();
        this.mailboxExecutor = mailboxExecutor;
        this.mailboxInventory = new ActorMailboxInventory(mailboxMap, this);
        this.recycler = new ActorRuntimeMailboxRecycler(mailboxMap, settings, this);
        this.observability = new ActorRuntimeObservability(this);
        ensureDispatcherRunning();
        this.dispatcherWatchdogFuture = ActorControlPlane.scheduler().scheduleWithFixedDelay(
                this::ensureDispatcherRunning,
                ActorRuntimeDefaults.DISPATCHER_WATCHDOG_MS,
                ActorRuntimeDefaults.DISPATCHER_WATCHDOG_MS,
                TimeUnit.MILLISECONDS
        );
        // 告警单独登记到进程级 ticker：节拍独立于 runtime 数量，也不与回收扫描抢线程。
        this.watchdogRegistration = ActorControlPlane.watchdogTicker().register(
                new ActorControlPlane.WatchdogTarget() {
                    @Override
                    public boolean isAlive() {
                        return active.get();
                    }

                    @Override
                    public void warnSlowSlices() {
                        observability.warnSlowSlices();
                    }
                });
        recycler.startIfNeeded();
    }

    /**
     * 按参数集创建 runtime。我给工厂与单测这个入口，档位记 {@code GLOBAL}。
     */
    static ActorRuntime create(ActorRuntimeSettings settings) {
        return create(ActorLane.NORMAL, settings);
    }

    /**
     * 按档位创建 runtime。我让档位出现在快照里，便于监控定位来源。
     */
    static ActorRuntime create(ActorLane lane, ActorRuntimeSettings settings) {
        return new ActorRuntime(lane, settings, ActorControlPlane.VIRTUAL_THREAD_EXECUTOR);
    }

    /**
     * 指定 mailbox 执行器创建 runtime（<b>单测专用</b>）。我留它只为验证"执行器不可用"时的收尾行为，
     * 例如抛 {@code RejectedExecutionException} 或 {@code Error} 时是否归还并发许可、复位调度标记、
     * 以及连续失败是否会让消息快速失败而不是无限自旋）。
     */
    static ActorRuntime createWithMailboxExecutor(ActorRuntimeSettings settings, ExecutorService mailboxExecutor) {
        return new ActorRuntime(ActorLane.NORMAL, settings, mailboxExecutor);
    }

    /**
     * 构造一个已异常完成的 future。我用它走快速失败路径，避免调用方悬挂。
     */
    private static <R> CompletableFuture<R> failedFuture(Throwable error) {
        CompletableFuture<R> future = new CompletableFuture<>();
        future.completeExceptionally(error);
        return future;
    }

    /**
     * 校验 actorId 非空。我在入口就挡，避免 ConcurrentHashMap 内部抛出语义不明确的 NPE。
     */
    private static void requireActorId(String actorId) {
        if (actorId == null || actorId.isBlank()) {
            throw new IllegalArgumentException("actorId must not be blank");
        }
    }

    /**
     * 拒绝「关闭时可丢弃」消息，判定依据是 lane 自己的策略（{@link ActorLane#rejectsDiscardOnShutdown()}）。
     * <p>
     * 这是 lane 语义的强制点：{@code CRITICAL} 的承诺是「关键消息不会因为某个调用点标记写错而被丢弃」。
     * 只靠默认值不够 —— 默认值可以被显式覆盖，所以这里在提交期直接拒绝。
     * <b>不能</b>改成「悄悄升级成 MUST_CONSUME」：那会让调用点以为它写的可丢语义生效了，
     * 而实际行为不同，属于静默改写语义。
     * <p>
     * 判定走策略而不是 {@code lane == CRITICAL}：lane 现在可以由下游登记（见 {@link ActorLane#define}），
     * 写死枚举常量会让自定义 lane 无法拥有「拒绝可丢消息」这条语义。
     *
     * @throws IllegalArgumentException 该 lane 拒绝 {@code DISCARD_ON_SHUTDOWN} 时
     */
    private void requireDispositionAllowed(String actorId, ActorShutdownDisposition disposition) {
        if (lane.rejectsDiscardOnShutdown() && disposition == ActorShutdownDisposition.DISCARD_ON_SHUTDOWN) {
            throw new IllegalArgumentException(
                    lane.name() + " lane rejects DISCARD_ON_SHUTDOWN messages: actorId=" + actorId
                            + "; 该 lane 的消息不可丢，请改走 NORMAL/BEST_EFFORT 或声明 MUST_CONSUME");
        }
    }

    /**
     * 邮箱持续被回收（重试耗尽）时的收尾异常。我在有返回值路径把它写进 future，而不是抛给调用方。
     */
    private static IllegalStateException retiredException(String actorId) {
        return new IllegalStateException("actor mailbox is being recycled, actorId=" + actorId);
    }

    /**
     * 同上，但无返回值路径没有 future 可写，所以我直接抛。
     */
    private static RejectedExecutionException retiredRejection(String actorId) {
        return new RejectedExecutionException("actor mailbox is being recycled, actorId=" + actorId);
    }

    /**
     * 关闭异常（有返回值路径）。我把它写进 future：关闭是异步收尾，不该打断提交线程。
     */
    private static IllegalStateException closedException() {
        return new IllegalStateException(ActorRuntimeDefaults.RUNTIME_CLOSED_MESSAGE);
    }

    /**
     * 关闭异常（无返回值路径）。我没有 future 可写，所以直接抛，让调用方立刻看到。
     * <p>
     * 两条路径的异常类型刻意不同（{@link RejectedExecutionException} vs {@link IllegalStateException}）：
     * 前者是"这次调用没被受理"的可重试语义（与邮箱满一致），后者只能从 future 观察到。
     */
    private static RejectedExecutionException closedRejection() {
        return new RejectedExecutionException(ActorRuntimeDefaults.RUNTIME_CLOSED_MESSAGE);
    }

    /**
     * 对候选投递"最后一次 passivation"。我要求每轮都对全部候选尝试：投递本身幂等，漏投才是问题。
     * <p>
     * 只把已摘除的从列表剔除，而不是把"已达成目标"的也剔除 —— 后者会让"投递完成后又有新消息到达"
     * 的邮箱再也得不到评估（那条消息的状态就没人保存）。
     * <p>
     * <b>每轮的开销已经压到"不拿锁"</b>：{@link ActorMailboxInventory#requestPassivation} 先用
     * {@code ActorMailbox#shutdownPassivationSettled()}（纯 volatile 读）跳过"已保存 / 在途"的邮箱，
     * 只对真正还需要投递的进锁。这个预判<b>每轮重新计算</b>，所以"投递完成后又有新消息"的邮箱
     * 下一轮仍会被问到 —— 与上面那条取舍不冲突。
     */
    private static void requestShutdownPassivation(List<ActorMailbox> holders) {
        ActorMailboxInventory.requestPassivation(holders);
    }

    /**
     * 确保 dispatcher 线程存活。我让看门狗负责拉起它：dispatcher 异常退出时消息就没人调度了。
     * <p>
     * 时序：
     * 1) 先读当前 dispatcher 引用；
     * 2) 如果还活着直接返回；
     * 3) 否则 CAS 抢占“提交权”，把 dispatcher 主循环提交到控制面线程池。
     * <p>
     * 异常路径：
     * - 如果并发竞争失败，直接返回等待下一次 watchdog 周期再检查。
     */
    private void ensureDispatcherRunning() {
        if (!active.get()) {
            return;
        }
        Thread current = dispatcherThreadRef.get();
        if (current != null && current.isAlive()) {
            return;
        }
        if (!dispatcherSubmitting.compareAndSet(false, true)) {
            return;
        }
        try {
            Future<?> dispatcherFuture = dispatcherExecutor.submit(() -> {
                Thread runningThread = Thread.currentThread();
                dispatcherThreadRef.set(runningThread);
                try {
                    dispatchLoop();
                } finally {
                    dispatcherThreadRef.compareAndSet(runningThread, null);
                    dispatcherSubmitting.set(false);
                }
            });
            dispatcherFutureRef.set(dispatcherFuture);
            if (current != null) {
                // dispatcher 异常退出后由 watchdog 拉起，我在这里保留重启日志。
                ActorLog.defaultLog.warn("<ActorRuntime> dispatcher restarted");
            }
        } catch (RuntimeException e) {
            dispatcherSubmitting.set(false);
            throw e;
        }
    }

    /**
     * 最终摘除（策略参与）。我让常规回收扫描走这条：它要求"状态已保存"才摘。
     * <p>
     * 包内可见（{@code public} 是为了满足 {@link ActorRuntimeMailboxRecyclerPort}）：
     * 接口方法不能收窄可见性，这是"把回收器拆出去"付出的唯一代价 —— 它仍在包内，对外部业务不可见。
     */
    @Override
    public boolean tryRemoveMailbox(ActorMailbox mailbox, long nowMillis) {
        return tryRemoveMailbox(mailbox, nowMillis, false);
    }

    /**
     * 当前正在执行的"必须消费"消息数量。我把它作为 {@link ActorMailboxInventoryPort} 的一部分暴露给清单。
     */
    @Override
    public long mustConsumeInFlight() {
        return mustConsumeInFlight.get();
    }

    /**
     * 最终摘除（可选"策略不参与"）。我让模块卸载走 ignoreLifecyclePolicy=true，
     * 常规回收扫描走 false（必须满足生命周期策略的空闲/离线条件）。
     * <p>
     * 两条路径都经过邮箱的提交锁，因此这里是唯一的摘除点。
     *
     * @return true 表示本次已成功回收该邮箱
     */
    @Override
    public boolean tryRemoveMailbox(ActorMailbox mailbox, long nowMillis, boolean ignoreLifecyclePolicy) {
        // 我要求"判定 + 摘除"与提交路径共用邮箱的提交锁，所以锁的持有者是邮箱、摘除动作由这里提供。
        if (!mailbox.tryRemove(m -> mailboxMap.remove(m.actorId(), m), nowMillis, ignoreLifecyclePolicy)) {
            return false;
        }
        if (!ignoreLifecyclePolicy) {
            // 我只统计"策略判定通过"的摘除（回收扫描、passivation 收尾），
            // 模块卸载 / 强制丢弃走 ignoreLifecyclePolicy=true，不算进回收面。
            recycledMailboxes.increment();
        }
        dispatchActorDestroy(mailbox);
        return true;
    }

    /**
     * 派发 actor 销毁回调。我要求它在独立线程执行、不持锁、不在回收线程上：回调可能阻塞。
     * <p>
     * 使用共享虚拟线程执行器：单次回调阻塞不会占用回收线程（控制面只有少量线程，服务所有 runtime），
     * 也不会占用并发窗口（此时许可已释放）。
     * <p>
     * 包内可见（而不是 private）：它是 {@link ActorMailboxInventoryPort} 的一部分 ——
     * "摘除一个邮箱之后要做的收尾"由邮箱清单那个协作者回调过来。
     * 收窄到 private 会让那次拆分无法成立（要么回调不回来，要么把索引的所有权搬走）。
     */
    @Override
    public void dispatchActorDestroy(ActorMailbox mailbox) {
        ManagedActor actor = mailbox.detachActor();
        if (actor == null) {
            return;
        }
        try {
            ActorControlPlane.VIRTUAL_THREAD_EXECUTOR.execute(() -> {
                try {
                    actor.onDestroy();
                } catch (Throwable t) {
                    ActorLog.defaultLog.error("<ActorRuntime> actor onDestroy failure", t);
                }
            });
        } catch (RuntimeException e) {
            // 执行器拒绝（极端情况）时我不让回收流程失败，只记录。
            ActorLog.defaultLog.error("<ActorRuntime> dispatch actor onDestroy failed", e);
        }
    }

    /**
     * dispatcher 自愈。我让它只做"探活 + 重启"，不参与调度决策。
     * <p>
     * 慢时间片告警<b>不在这里</b>：它由进程级 ticker 驱动（见
     * {@link ActorControlPlane#watchdogTicker()}）。两者曾经共用这一个定时任务，
     * 结果告警的 1 秒节拍被回收扫描或大量 runtime 的排队推迟，短窗口内的慢时间片就漏报了。
     * <p>
     * 异常路径：
     * - 自愈自身异常仅记录日志，循环继续，避免一次故障导致永久失护。
     */
    private void watchDispatcherOnce() {
        if (!active.get()) {
            return;
        }
        try {
            ensureDispatcherRunning();
        } catch (Throwable t) {
            ActorLog.defaultLog.error("<ActorRuntime> dispatcher watchdog failure", t);
        }
    }

    /**
     * 邮箱被摘除后的回调。我让它在提交锁内被调用，好让计数与摘除是同一步。
     * <p>
     * 它只做一件事：把回收器的"要求回收的邮箱数"减掉 —— 那个计数是空转短路的依据，
     * 不减的后果是回收线程继续空扫（无害）；但若计数被减成负数，短路就再也不会生效，
     * 所以回收器那一侧把下限夹在 0（见 {@code ActorRuntimeMailboxRecycler#onMailboxRetired}）。
     */
    void onMailboxRetired(ActorMailbox mailbox) {
        // 摘除的唯一出口（ActorMailbox#markRetired 在三条摘除路径上都会走到这里），
        // 所以归属域索引的注销放在这一处，新增摘除路径不必各自记得。
        scopeIndex.unregister(mailbox.actorId());
        recycler.onMailboxRetired(mailbox);
    }

    /**
     * 该邮箱的运行时计数钩子。我把"提交被拒 / passivation 失败"两条计数收在一处，观测出口只认它。
     * <p>
     * 保留在 runtime 上（而不是让邮箱直接拿观测面）是为了让"邮箱 → runtime"这条唯一的
     * 反向依赖保持原样：邮箱只认识 owner，不认识 runtime 内部的任何协作者。
     */
    void onSubmissionRejected() {
        observability.onSubmissionRejected();
    }

    /**
     * passivation 未获批准时的回调。我累计计数，让"落库在失败"这件事在观测面可见。
     */
    void onPassivationFailure() {
        observability.onPassivationFailure();
    }

    /**
     * 某个模块被额度挡回去的累计次数。我只读、0 表示从未被挡 —— 这是"额度不够"最精确的信号。
     * <p>
     * 语义与读者见 {@link ActorRuntimeObservability#typePermitDenied(String)}；
     * 这里是转发（调用方 {@code ActorManager#typePermitStats()} 与用例都按 runtime 访问）。
     *
     * @param module 模块名；未出现过拒绝时返回 0
     */
    long typePermitDenied(String module) {
        return observability.typePermitDenied(module);
    }

    /**
     * 采集本档位的运行态快照。我只提供读数，组装在观测面里做。
     */
    ActorRuntimeStats stats() {
        return observability.snapshot();
    }

    /**
     * 回收面读数。我把它作为 {@link ActorRuntimeObservabilityPort} 的一部分交出去。
     * <p>
     * 为什么由 runtime 组装而不是观测面自己取：它需要回收器的 5 个读数与
     * {@code recycledMailboxes} 一起，而后者留在 runtime（见该字段注释）——
     * 让观测面自己去凑就得认识回收器，那就成了"观测面依赖回收器"。
     */
    @Override
    public ActorRecycleStats recycleStats() {
        return new ActorRecycleStats(
                recycler.recyclableMailboxCount(),
                recycler.scannedMailboxes(),
                recycledMailboxes.sum(),
                recycler.triggeredByTick(),
                recycler.triggeredByCount(),
                recycler.triggeredByPressure()
        );
    }

    /**
     * 本 lane。放进观测端口，好让快照能标识来源。
     */
    @Override
    public ActorLane lane() {
        return lane;
    }

    /**
     * 当前窗口大小（含自动扩容）。它是 lane 的唯一并发上限。
     */
    int windowSize() {
        return currentWindow.get();
    }

    /**
     * 把窗口扩到 {@code target}（只增不减）。成功时释放 {@code target - current} 个许可。
     * <p>
     * <b>只增不减</b>：缩窗口会让已经持有许可的执行体超发（它占着一个不存在的位置），
     * 属于危险动作，这里不做。CAS 失败重试即可，扩容是低频动作（周期上报触发）。
     *
     * @return 真的扩了返回 true；{@code target <= current} 返回 false
     */
    boolean expandWindowTo(int target) {
        while (true) {
            int current = currentWindow.get();
            if (target <= current) {
                return false;
            }
            if (currentWindow.compareAndSet(current, target)) {
                permits.release(target - current);
                return true;
            }
        }
    }

    /**
     * 设置归属域解析器。只在启动期设置一次。
     */
    void setScopeResolver(Function<String, ActorScope> resolver) {
        this.scopeResolver = resolver == null ? actorId -> null : resolver;
    }

    /**
     * 归属域索引（诊断与 closeScope 用）。
     */
    ActorScopeIndex scopeIndex() {
        return scopeIndex;
    }

    /**
     * 当前邮箱数。我按 Map 大小给，不额外维护计数（多一个计数就多一处可能不一致）。
     */
    @Override
    public int mailboxCount() {
        return mailboxMap.size();
    }

    /**
     * 中央 ready 队列深度。我直接读队列大小：它是"待调度积压"的直接读数。
     */
    @Override
    public int readyQueueDepth() {
        return readyMailboxes.size();
    }

    /**
     * 溢出队列深度。我单独读它：溢出非零说明 ready 队列已经不够用了。
     */
    @Override
    public int overflowQueueDepth() {
        return overflowMailboxes.size();
    }

    /**
     * 正在执行时间片的邮箱集合。我把它交出去，让观测面能算"窗口用了多少"。
     * <p>
     * 返回的是<b>活视图</b>（不复制）：观测面只在"取 size"与"遍历告警"两处用它，
     * 复制一份反而会让"看到的是快照还是现状"变得含混。约定见接口注释：调用方只读。
     */
    @Override
    public Collection<ActorMailbox> runningSlices() {
        return runningSlices;
    }

    /**
     * 提交有返回值消息。我按 actorId 路由，返回的 future 由消息体执行完兑现。
     * <p>
     * 邮箱生命周期与容量由 {@link ActorMailboxConfigResolver} 在首次创建邮箱时解析。
     * <p>
     * 若邮箱刚被回收线程判定可回收并摘除，本次提交会重新获取邮箱后重试，
     * 避免消息落进已摘除的邮箱、与后续新建邮箱并行执行。
     */
    <R> CompletableFuture<R> submit(String actorId, ActorMessage<R> message) {
        requireActorId(actorId);
        Objects.requireNonNull(message, "message must not be null");
        requireDispositionAllowed(actorId, message.shutdownDisposition());
        if (closed()) {
            return failedFuture(closedException());
        }
        CompletableFuture<R> future = submitToMailbox(actorId, mailbox -> mailbox.submit(message), "submit");
        return future != null ? future : failedFuture(retiredException(actorId));
    }

    /**
     * 提交有返回值消息，<b>直接携带关闭语义</b>。
     */
    <R> CompletableFuture<R> submit(
            String actorId,
            Supplier<R> action,
            ActorShutdownDisposition shutdownDisposition
    ) {
        requireActorId(actorId);
        Objects.requireNonNull(action, "action must not be null");
        if (closed()) {
            return failedFuture(closedException());
        }
        CompletableFuture<R> future = submitToMailbox(
                actorId,
                mailbox -> mailbox.submit(action, shutdownDisposition),
                "submit"
        );
        return future != null ? future : failedFuture(retiredException(actorId));
    }

    /**
     * 提交无返回值任务。我给"只要副作用"的调用点一个不必写 {@code return null} 的入口。
     * <p>
     * 邮箱生命周期与容量由 {@link ActorMailboxConfigResolver} 在首次创建邮箱时解析。
     *
     * @throws RejectedExecutionException runtime 已关闭、邮箱已满（背压），或邮箱持续被回收
     */
    void submit(String actorId, ActorTask task) {
        requireActorId(actorId);
        Objects.requireNonNull(task, "task must not be null");
        if (closed()) {
            throw closedRejection();
        }
        Boolean accepted = submitToMailbox(
                actorId, mailbox -> mailbox.submit(task) ? Boolean.TRUE : null, "submitTask");
        if (accepted == null) {
            throw retiredRejection(actorId);
        }
    }

    /**
     * 提交无返回值任务，<b>直接携带关闭语义</b>。业务侧（模块入口）走这条路径。
     *
     * @throws RejectedExecutionException runtime 已关闭、邮箱已满（背压），或邮箱持续被回收
     */
    void submit(
            String actorId,
            Runnable action,
            ActorShutdownDisposition shutdownDisposition
    ) {
        requireActorId(actorId);
        Objects.requireNonNull(action, "action must not be null");
        requireDispositionAllowed(actorId, shutdownDisposition);
        if (closed()) {
            throw closedRejection();
        }
        Boolean accepted = submitToMailbox(
                actorId,
                mailbox -> mailbox.submit(action, shutdownDisposition) ? Boolean.TRUE : null,
                "submitTask"
        );
        if (accepted == null) {
            throw retiredRejection(actorId);
        }
    }

    /**
     * 提交操作型消息（有状态 actor）。我让框架在串行上下文里注入实例，业务不必自己查。
     *
     * @throws RejectedExecutionException runtime 已关闭、邮箱已满（背压），或邮箱持续被回收
     */
    void submitAction(
            String actorId,
            ActorAction<ManagedActor> action,
            ActorShutdownDisposition shutdownDisposition
    ) {
        requireActorId(actorId);
        Objects.requireNonNull(action, "action must not be null");
        requireDispositionAllowed(actorId, shutdownDisposition);
        if (closed()) {
            throw closedRejection();
        }
        Boolean accepted = submitToMailbox(
                actorId,
                mailbox -> mailbox.submitAction(action, shutdownDisposition) ? Boolean.TRUE : null,
                "submitAction"
        );
        if (accepted == null) {
            throw retiredRejection(actorId);
        }
    }

    /**
     * 提交查询型消息（有状态 actor）。我让结果写进 future，调用方不必轮询。
     */
    <R> CompletableFuture<R> submitQuery(
            String actorId,
            ActorQuery<ManagedActor, R> query,
            ActorShutdownDisposition shutdownDisposition
    ) {
        requireActorId(actorId);
        Objects.requireNonNull(query, "query must not be null");
        requireDispositionAllowed(actorId, shutdownDisposition);
        if (closed()) {
            return failedFuture(closedException());
        }
        CompletableFuture<R> future = submitToMailbox(
                actorId,
                mailbox -> mailbox.submitQuery(query, shutdownDisposition),
                "submitQuery"
        );
        return future != null ? future : failedFuture(retiredException(actorId));
    }

    /**
     * 提交到目标邮箱的<b>唯一</b>路径。我把"取邮箱 → 入队 → 退休重试"收在这里，避免多份实现各自重试。
     * <p>
     * 为什么要重试：提交与回收天然有竞态窗口 —— 提交线程可能刚好拿到一个已被回收线程判定可回收的邮箱。
     * {@code RETIRED} 是这条竞态的正常结果（不是错误），换新邮箱重试即可；重试次数上限见
     * {@link ActorRuntimeDefaults#MAILBOX_ACQUIRE_MAX_ATTEMPTS}。
     * <p>
     * 4 个提交方法（无状态任务/消息、有状态操作/查询）只差"调用邮箱的哪个方法"，因此统一到这里，
     * 避免四份几乎相同的循环各自漂移（例如某个分支漏了重试上限）。
     * <p>
     * <b>收尾动作由调用方决定</b>：本方法只负责重试并把结果原样返回（{@code null} = 重试耗尽），
     * 因为"抛异常还是写 future"取决于调用方是否有返回值 —— 把这层判断写入本方法就得靠隐式标记
     * （例如按传入的方法名字符串分支），那正是要避免的约定。
     *
     * @param attempt 单次入队动作：返回 {@code null} 表示邮箱已退休需重试；抛异常表示背压拒绝等快速失败
     * @return 入队动作的返回值；重试耗尽时返回 {@code null}
     */
    private <T> T submitToMailbox(String actorId, Function<ActorMailbox, T> attempt, String kind) {
        for (int i = 0; i < ActorRuntimeDefaults.MAILBOX_ACQUIRE_MAX_ATTEMPTS; i++) {
            MailboxAcquire acquire = acquireMailboxWithSignals(actorId);
            T result = attempt.apply(acquire.mailbox);
            if (result != null) {
                return result;
            }
        }
        ActorLog.defaultLog.error(
                "<ActorRuntime> mailbox retired on {}, actorId={}, attempts={}",
                kind, actorId, ActorRuntimeDefaults.MAILBOX_ACQUIRE_MAX_ATTEMPTS
        );
        return null;
    }

    /**
     * runtime 是否已停止接收新消息。我用它做关闭第一阶段的判据。
     */
    private boolean closed() {
        return !accepting.get() || !active.get();
    }

    /**
     * 获取邮箱并触发"新建 actor / 资源压力"两类扫描信号。我让这两条信号在同一个入口发出，避免漏掉一条。
     */
    private MailboxAcquire acquireMailboxWithSignals(String actorId) {
        MailboxAcquire acquire = acquireMailbox(actorId);
        if (acquire.created) {
            if (recycler.neededFor(acquire.mailbox)) {
                // 该 actor 自己要求回收、或触发策略需要扫描时，我按需启动回收线程。
                recycler.ensureRunning();
            }
            recycler.onActorCreated();
        }
        recycler.onResourcePressure();
        return acquire;
    }

    /**
     * 设置 mailbox 参数解析器。我只允许在启动期设置一次，运行期改会让已建邮箱与新建邮箱口径不一致。
     * <p>
     * 仅在 actor 首次创建邮箱时调用该解析器，邮箱已存在时不再触发。
     */
    void setMailboxConfigResolver(ActorMailboxConfigResolver resolver) {
        this.mailboxConfigResolver = resolver == null ? ActorMailboxConfigResolver.DEFAULT : resolver;
    }

    /**
     * 获取 actor mailbox，不存在时创建并原子放入。我用 {@code putIfAbsent}：并发首次提交只能建一个。
     * <p>
     * 先无锁读，再用 putIfAbsent 争抢创建权，尽量缩短 map 写路径上的临界区。
     */
    private MailboxAcquire acquireMailbox(String actorId) {
        ActorMailbox mailbox = mailboxMap.get(actorId);
        if (mailbox != null) {
            return MailboxAcquire.existing(mailbox);
        }
        // 归属域只在创建路径解析一次。防复活检查必须在建邮箱之前：
        // 否则 closeScope 与「恰好在此刻创建」会交叉，建出一个已经不该存在的 actor。
        ActorScope scope = scopeResolver.apply(actorId);
        if (scope != null && scopeIndex.isClosing(scope)) {
            throw new RejectedExecutionException(
                    "actor scope is closing, reject creating actor: scope=" + scope + ", actorId=" + actorId);
        }
        ActorMailboxConfig config = mailboxConfigResolver.resolve(actorId);
        if (config == null) {
            config = ActorMailboxConfig.DEFAULT;
        }
        ActorMailbox created = createMailbox(
                actorId,
                config.lifecyclePolicy(),
                config.mailboxCapacity(),
                config.typePermit(),
                config.actorFactory()
        );
        ActorMailbox raced = mailboxMap.putIfAbsent(actorId, created);
        if (raced == null) {
            // 只对真正进索引的那个实例登记归属域：争抢失败的 created 从未进索引，不能算。
            if (scope != null) {
                scopeIndex.register(actorId, scope);
            }
            // 我登记"要求回收的邮箱数"：它是回收器空转短路的唯一依据，所以必须在入索引之后、
            // 且只对真正进索引的那个实例登记（争抢失败的 created 从未进索引，不能算）。
            recycler.onMailboxCreated(created);
            return MailboxAcquire.created(created);
        }
        return MailboxAcquire.existing(raced);
    }

    /**
     * 创建 mailbox 实例（尚未放入 map）。我把"创建"与"入索引"分开，好让失败时不会留下半个邮箱。
     */
    private ActorMailbox createMailbox(
            String actorId,
            ActorLifecyclePolicy lifecyclePolicy,
            int requestedMailboxCapacity,
            TypePermitGate typePermit,
            ActorFactory<?> actorFactory
    ) {
        return new ActorMailbox(
                this,
                actorId,
                chooseMailboxPolicy(lifecyclePolicy),
                chooseMailboxCapacity(requestedMailboxCapacity),
                typePermit,
                actorFactory
        );
    }

    /**
     * 计算 ready 队列占用率（0-100）。我把它作为压力触发的输入之一。
     * <p>
     * 包内可见：它是 {@link ActorRuntimeMailboxRecyclerPort} 的一部分（回收器不该自己去碰 ready 队列）。
     */
    @Override
    public int readyQueueUsagePercent() {
        int size = readyMailboxes.size();
        int capacity = size + readyMailboxes.remainingCapacity();
        if (capacity <= 0) {
            return 0;
        }
        return (size * 100) / capacity;
    }

    /**
     * 并发许可使用率（0-100）。我把它作为压力触发的另一个输入。
     */
    @Override
    public int permitUsagePercent() {
        int window = currentWindow.get();
        if (window <= 0) {
            return 0;
        }
        return ((window - permits.availablePermits()) * 100) / window;
    }

    /**
     * runtime 是否仍处于可运行状态。我把它交给回收器，好让它关闭后不再扫描。
     */
    @Override
    public boolean isActive() {
        return active.get();
    }

    /**
     * 决定 mailbox 的最终策略。我按<b>显式入参优先、否则用档位默认</b>的顺序取，避免两处各判一次。
     * <p>
     * 完整优先级链（<b>两层</b>，改之前是三层）：
     * <ol>
     *   <li><b>显式策略</b>：{@link ActorMailboxConfigResolver} 给出的非 null 值 ——
     *       {@link ActorMailboxConfig}；</li>
     *   <li><b>档位默认</b>：{@code actor_runtime.xml} 的 {@code lifecycle}（本方法兜底）。</li>
     * </ol>
     * 为什么第 2 层只在这里算：入口的默认实现一律返回 {@code null} = 未指定，
     * "未指定"的含义只在本方法定义（2026-09-24 之前中间还有一层"按维度注册的规则"，
     * 它带来 3 个类型 + 2 个进程级静态状态而业务侧零使用，已删除）。
     * <p>
     * 时序：只在邮箱创建阶段调用一次，不在运行期热切换（策略在邮箱生命周期内不变）。
     */
    private ActorLifecyclePolicy chooseMailboxPolicy(ActorLifecyclePolicy explicitPolicy) {
        return explicitPolicy != null ? explicitPolicy : defaultLifecyclePolicy;
    }

    private int chooseMailboxCapacity(int requestedMailboxCapacity) {
        if (requestedMailboxCapacity <= 0) {
            return mailboxCapacity;
        }
        return requestedMailboxCapacity;
    }

    /**
     * 中央调度循环。我让它只做"取 mailbox → 拿许可 → 交执行"，不执行消息体。
     * <p>
     * 时序：
     * 0) 先把溢出队列中的 mailbox 回填到 ready 队列；
     * 1) 从 ready 队列取一个 mailbox（等待超时则回到步骤 0）；
     * 2) 获取并发许可（不可中断版本，避免已出队 mailbox 丢失）；
     * 3) 把 mailbox 交给虚拟线程执行。
     * <p>
     * 异常路径：
     * - 调度线程中断：仅在关闭态退出；
     * - 调度执行器拒绝：归还许可并重新请求该 mailbox 调度；
     * - 其他异常：记录日志并继续循环，避免调度器整体退出。
     */
    private void dispatchLoop() {
        while (active.get()) {
            try {
                // 我每轮先把溢出邮箱补回有界队列：否则恢复时机就依赖"ready 队列恰好为空"。
                refillReadyQueueFromOverflow();
                // 我要求只有 dispatcher 线程负责调度：
                // submit 线程只负责投递消息，不参与 permit/执行判断。
                ActorMailbox mailbox = readyMailboxes.pollFirst(ActorRuntimeDefaults.READY_QUEUE_POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (mailbox == null) {
                    continue;
                }
                mailbox.clearEnqueued();
                // 我先取<b>模块许可</b>（非阻塞）、再取窗口许可：顺序反了会让模块额度形同虚设。
                // 拿不到模块许可时我<b>不占窗口</b>、也不 park：把它登记到该模块的等待队列后直接让出，
                // 由该模块的许可 release 负责唤醒（见 ActorMailbox#wakeFromTypeWaitQueue）。
                // 这样即不会被热点模块的限流"连坐"睡 1ms，也不会空转烧 CPU。
                if (!mailbox.acquireTypePermitOrPark()) {
                    // 已登记等待队列：本次不占窗口、不执行，等待唤醒后重新入 ready 队列。
                    observability.recordTypePermitDenied(mailbox);
                    continue;
                }
                // 并发上限我统一交给 dispatcher 取许可来控制，别在执行侧再判一次。
                // 使用不可中断版本，避免中断导致已出队的 mailbox 丢失。
                permits.acquireUninterruptibly();
                final ActorMailbox mailboxToRun = mailbox;
                try {
                    mailboxExecutor.execute(() -> runMailbox(mailboxToRun));
                    scheduleFailureStreak.set(0);
                } catch (Throwable t) {
                    // 我必须捕获 Throwable 而不只是 RuntimeException：创建虚拟线程失败可能抛 Error，
                    // 而这条路径承担<b>资源回收</b>职责（释放并发许可与模块许可、复位 running、重新入队）——
                    // 漏掉 Error 会留下"许可永久泄漏 + 邮箱 running 永远为 true（消息不执行且永不回收）"的持久损伤。
                    onScheduleFailure(mailboxToRun, t);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (!active.get()) {
                    return;
                }
                ActorLog.defaultLog.warn("<ActorRuntime> dispatcher interrupted while active");
            } catch (Throwable t) {
                // 我在这里捕获所有异常，防止 dispatcher 线程因未捕获异常退出。
                ActorLog.defaultLog.error("<ActorRuntime> dispatcher loop failure", t);
            }
        }
    }

    /**
     * 把 mailbox 放入中央 ready 队列。我让邮箱侧通过回调进来，避免它自己认识队列结构。
     * <p>
     * 时序：
     * - 一律入队尾（offerLast）：不做跨 actor 插队，保证 ready 队列是 FIFO；
     * - 入队前用 inReadyQueue 做一次 CAS，保证同一 mailbox 不会重复入队；
     * - ready 队列满时不丢 mailbox：登记到溢出队列（overflowMailboxes），由 dispatcher 以 O(1) 回填。
     * <p>
     * 异常路径：
     * - 关闭态下会快速失败并清理该邮箱待处理消息。
     */
    void scheduleMailbox(ActorMailbox mailbox) {
        if (!active.get()) {
            mailbox.markIdle();
            mailbox.failPendingForClosedRuntime();
            return;
        }
        // 我用 inReadyQueue 标记"已在队列中"，避免同一个 mailbox 被重复入队。
        if (!mailbox.tryMarkEnqueued()) {
            return;
        }
        boolean offered = readyMailboxes.offerLast(mailbox);
        if (offered) {
            return;
        }
        // ready 队列满时我不丢 mailbox：放进溢出队列并打标记，由 dispatcher 以 O(1) 回填。
        mailbox.clearEnqueued();
        if (mailbox.tryMarkOverflowQueued()) {
            overflowMailboxes.add(mailbox);
        }
    }

    /**
     * 是否仍在接收新消息。我把它暴露给邮箱执行循环，关闭后不再接新活。
     */
    boolean acceptingMessages() {
        return accepting.get();
    }

    /**
     * 时间片：单次调度最多消费多少条消息。我把它交给邮箱执行循环，避免热点 actor 长期占位。
     */
    int maxMessagesPerSchedule() {
        return maxMessagesPerSchedule;
    }

    /**
     * 登记一条"必须消费"的消息开始执行。关闭阶段据此等待排空。
     */
    void mustConsumeStarted() {
        mustConsumeInFlight.incrementAndGet();
    }

    /**
     * 登记一条"必须消费"的消息执行结束。我要求它与上一条成对调用，否则关闭会一直等。
     */
    void mustConsumeFinished() {
        mustConsumeInFlight.decrementAndGet();
    }

    /**
     * 提交 mailbox 失败时的收尾。我要求归还许可、复位调度标记，并按连续失败次数决定
     * "重新入队再试"还是"放弃并让消息快速失败"。
     * <p>
     * 为什么需要"放弃"分支：连续失败说明执行器已不可用，此时重新入队只会让 dispatcher 高频自旋
     * （ready 队列始终非空 → {@code pollFirst} 立即返回 → 再次提交 → 再次失败），消息依然不会执行。
     * 把消息快速失败掉，调用方能立刻看到明确异常，比静默悬挂更符合"背压要可见"的设计。
     */
    private void onScheduleFailure(ActorMailbox mailbox, Throwable cause) {
        permits.release();
        // 模块许可是 dispatcher 取到邮箱时拿的，提交失败我必须一并归还，否则模块额度会漏。
        mailbox.releaseTypePermit();
        mailbox.markIdle();
        observability.onScheduleFailure();
        int failures = scheduleFailureStreak.incrementAndGet();
        if (failures >= ActorRuntimeDefaults.SCHEDULE_FAILURE_TOLERANCE) {
            scheduleFailureStreak.set(0);
            mailbox.failPendingForClosedRuntime();
            ActorLog.defaultLog.error(
                    "<ActorRuntime> give up scheduling mailbox (executor unavailable), actorId={}, consecutiveFailures={}",
                    mailbox.actorId(), failures, cause);
            return;
        }
        if (mailbox.hasPending()) {
            // 偶发失败时我把它放回 ready 队列，避免消息悬挂。
            mailbox.requestSchedule();
        }
        ActorLog.defaultLog.error(
                "<ActorRuntime> schedule mailbox failed, actorId={}, consecutiveFailures={}",
                mailbox.actorId(), failures, cause);
    }

    /**
     * 尝试把溢出队列里的邮箱回填到 ready 队列。我每轮都试一次，不让恢复时机依赖巧合。
     * <p>
     * 时序：
     * - 仅在 ready 队列有容量时执行；
     * - 从溢出队列 O(1) 取出，CAS 抢占 overflow 标记，避免重复回填（重复入队元素会被跳过）；
     * - 回填仍放不下时保留标记与队列位置，等待下一轮。
     * <p>
     * 该路径不做全量扫描、也不设置 mailbox 总数门槛，保证溢出邮箱一定能被回填。
     */
    private void refillReadyQueueFromOverflow() {
        if (overflowMailboxes.isEmpty() || readyMailboxes.remainingCapacity() <= 0) {
            return;
        }
        ActorMailbox mailbox;
        while (readyMailboxes.remainingCapacity() > 0 && (mailbox = overflowMailboxes.poll()) != null) {
            if (!mailbox.clearOverflowQueued()) {
                continue;
            }
            scheduleMailbox(mailbox);
            if (!mailbox.isEnqueued()) {
                // 调度失败时我已把 mailbox 放回溢出队列并恢复标记，交回下一轮处理。
                return;
            }
        }
    }

    /**
     * 执行单个 mailbox。我按时间片消费，并在结束时释放许可、按需重新调度。
     * <p>
     * 时序：
     * - 每次处理一个“消息时间片”；
     * - 若队列还有积压且系统并发富余，可自续跑；
     * - 否则回到 dispatcher 等待下一次调度。
     * <p>
     * 异常路径：
     * - 无论执行是否异常，finally 块都会释放并发许可并恢复调度状态。
     */
    private void runMailbox(ActorMailbox mailbox) {
        mailbox.markSliceStarted();
        runningSlices.add(mailbox);
        boolean rescheduleByDispatcher = false;
        try {
            while (active.get()) {
                // 我单次只消费一个时间片，避免热点 actor 长时间占用执行资源。
                mailbox.drainOneScheduleSlice();
                if (!mailbox.hasPending()) {
                    break;
                }
                // 我尝试"自调用"续跑：系统还有空闲许可时，当前工作线程直接处理下一片。
                // 如果许可已耗尽，则让回中央 dispatcher 排队调度，避免在高压下长期独占。
                if (!canSelfContinueNow(mailbox)) {
                    rescheduleByDispatcher = true;
                    break;
                }
            }
        } catch (Throwable t) {
            ActorLog.defaultLog.error("<ActorRuntime> mailbox run failure", t);
        } finally {
            runningSlices.remove(mailbox);
            // 先补判再清开始时间：告警的第二个触发点是"时间片结束"，它不依赖看门狗的 tick 落点。
            observability.onSliceFinished(mailbox, System.currentTimeMillis());
            mailbox.markSliceFinished();
            permits.release();
            mailbox.releaseTypePermit();
            mailbox.markIdle();
            if (mailbox.isPassivationApproved()) {
                // passivation 批准销毁后，我在 running 复位之后再尝试最终摘除（否则 canRecycle 不成立）。
                mailbox.finalizePassivation();
            }
            if (!active.get()) {
                mailbox.failPendingForClosedRuntime();
            } else if (rescheduleByDispatcher || mailbox.hasPending()) {
                mailbox.requestSchedule();
            }
        }
    }

    /**
     * 探测是否允许邮箱在线程内"自续跑"。我把它做成<b>纯只读</b>探测，不改变任何状态。
     * <p>
     * 旧实现用 {@code tryAcquire()+release()} 探测：每次自续判定都对全局 {@link Semaphore}
     * 做两次原子写，高吞吐下造成跨核缓存行乒乓；而且它<b>只看窗口、不看模块额度</b> ——
     * 窗口富余但模块额度已打满时，热点 actor 会无限自续跑，把同模块的其它邮箱饿死。
     * <p>
     * 现在只看两处无锁读数：全局窗口 {@code availablePermits()>0} 与模块 {@code hasSparePermit()}
     * （后者还要求"该模块没有等待者"，让排队的同模块邮箱先跑）。探测有轻微竞态是允许的：
     * 自续跑本来就不额外占许可，最坏只是多跑一片再让出。
     */
    private boolean canSelfContinueNow(ActorMailbox mailbox) {
        if (!active.get()) {
            return false;
        }
        return permits.availablePermits() > 0 && mailbox.hasSpareTypePermit();
    }

    /**
     * 按指定超时执行优雅关闭。我按"停止接收 → 丢弃可丢 → passivation → 排空 → 强制收敛"的顺序走。
     * <p>
     * 五步：停止接收 → 丢弃可丢弃消息 → <b>给有状态 actor 最后一次 passivation</b> → 排空必须消费的消息 →
     * 强制收敛（对残留 actor 回调 onDestroy，并清空邮箱索引）。
     * <p>
     * 为什么必须有关服 passivation：{@link ManagedActor#onPassivate()} 是业务唯一的"退出前落库"时机，
     * 而回收扫描在默认策略（{@code ALWAYS_ALIVE}）下永远不会发起它 —— 关服若也不发起，状态就静默丢失。
     * 这里<b>刻意不看生命周期策略</b>（关服问的是"有没有状态要保存"，不是"该不该回收"）。
     */
    public void shutdownGracefully(long timeoutMs) {
        if (!shutdownStarted.compareAndSet(false, true)) {
            return;
        }
        accepting.set(false);
        mailboxInventory.dropDiscardablePending();
        // 我先记下"可能持有状态"的邮箱：它们可能正在执行、或 actor 还没建，等待期间要反复补投。
        List<ActorMailbox> pendingPassivation = mailboxInventory.stateHolders();
        requestShutdownPassivation(pendingPassivation);
        mailboxInventory.requestDrainScan();
        ensureDispatcherRunning();
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(ActorRuntimeDefaults.MIN_GRACEFUL_SHUTDOWN_WAIT_MS, timeoutMs));
        // 收敛条件必须同时覆盖「必须消费的消息」与「尚未落库的有状态邮箱」：
        // 后者在「首轮投递时邮箱正忙、随即空闲」时会漏检，导致最后一行补投刚入队的 passivation
        // 被随后的 forceShutdown() 直接 fail 掉（onPassivate 根本没执行，状态静默丢失）。
        while ((mailboxInventory.hasMustConsumePendingWork()
                || mailboxInventory.hasPendingShutdownPassivation(pendingPassivation))
                && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(ActorRuntimeDefaults.GRACEFUL_SHUTDOWN_POLL_MS));
            // 首轮投递时它们可能还在执行或有积压，我在这里补投；已投递/已退休的不再重复处理。
            requestShutdownPassivation(pendingPassivation);
            if (Thread.interrupted()) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        forceShutdown();
    }

    /**
     * 当前仍属于该 module 的邮箱数量。我用它做模块重绑校验。
     * <p>
     * 只是转发到 {@link ActorMailboxInventory}：对外（{@code ActorManager}）的入口留在本类，
     * 实现搬到协作者里 —— 调用方不该因为内部拆了类而改签名。
     */
    int countMailboxesOfType(String module) {
        return mailboxInventory.countOfType(module);
    }

    /**
     * 该 module 的遗留邮箱样例 actorId。我在报错里给几个样例，好让人直接定位而不是只看数量。
     */
    List<String> sampleMailboxIdsOfType(String module, int limit) {
        return mailboxInventory.sampleIdsOfType(module, limit);
    }

    /**
     * 摘除某个 module 的全部邮箱，返回成功摘除的数量。我让模块卸载走这条（含一次 passivation）。
     * <p>
     * 语义与取舍见 {@link ActorMailboxInventory#removeMailboxesOfType}（实现已搬到那里）。
     */
    int removeMailboxesOfType(String module, long timeoutMs) {
        return mailboxInventory.removeMailboxesOfType(module, timeoutMs);
    }

    /**
     * 摘除指定 actorId 的邮箱（{@code closeScope} 用），返回成功摘除的数量。
     * <p>
     * 与按类型前缀摘除的区别只有一个：目标是「归属域快照里的 actorId」，可能跨多个类型 / lane。
     * 收尾动作完全相同（passivation → 等空闲 → 摘除），所以共用同一段实现。
     */
    int removeMailboxesOfIds(Collection<String> actorIds, long timeoutMs) {
        return mailboxInventory.removeMailboxesOfIds(actorIds, timeoutMs);
    }

    /**
     * <b>危险动作</b>：丢弃某个 module 的全部邮箱。我明确它不要求"状态已保存" —— 未落库的状态会丢。
     * <p>
     * 语义与取舍见 {@link ActorMailboxInventory#discardMailboxesOfType}（实现已搬到那里）。
     */
    int discardMailboxesOfType(String module) {
        return mailboxInventory.discardMailboxesOfType(module);
    }

    /**
     * 关闭收尾。我在这里取消调度、清理残留队列并收敛执行器。
     * <p>
     * 注意：虚拟线程执行器为全局共享，不在此处关闭，
     * 由各 runtime 的 {@code active} 标记与 {@link Semaphore} 共同保证任务自然收敛。
     */
    private void forceShutdown() {
        if (!active.compareAndSet(true, false)) {
            return;
        }
        Future<?> dispatcherFuture = dispatcherFutureRef.getAndSet(null);
        if (dispatcherFuture != null) {
            dispatcherFuture.cancel(true);
        }
        Thread dispatcherThread = dispatcherThreadRef.getAndSet(null);
        if (dispatcherThread != null) {
            dispatcherThread.interrupt();
        }
        dispatcherSubmitting.set(false);
        dispatcherExecutor.shutdownNow();
        if (dispatcherWatchdogFuture != null) {
            dispatcherWatchdogFuture.cancel(true);
        }
        // 从进程级告警 ticker 里摘出去：否则它会每 tick 都读到这个已关闭的 runtime。
        watchdogRegistration.run();
        recycler.cancel();
        readyMailboxes.clear();
        overflowMailboxes.clear();
        // 我一趟遍历做两件事：① 把残留邮箱里未消费的消息快速失败（否则调用方会悬挂到进程退出）；
        // ② 派发 onDestroy —— 语义是"通知"而非"保存"（见 ManagedActor#onDestroy），
        // 但不回调会让业务持有的句柄/监听在进程退出前一直没机会释放。
        // 两件事之间没有状态变化，所以刻意合成一趟：分两趟在 2 万 actor 时白走一遍
        // （mailboxMap.values() 的遍历本身不分配，但每趟都是一次全量扫描）。
        for (ActorMailbox mailbox : mailboxMap.values()) {
            // 先置 retired 并排空残留消息（持邮箱提交锁），再派发 onDestroy。
            // 顺序关键：只排空不置 retired 时，越过 closed() 检查的在途提交仍可能再入队一条消息，
            // 而此刻 running 可能仍是 true → 那条消息既不执行也不 fail（CompletableFuture 永久悬挂）。
            // failAndRetireForClosedRuntime() 在锁内置 retired，与 offer() 的锁内复核一起封死这个窗口。
            mailbox.failAndRetireForClosedRuntime();
            dispatchActorDestroy(mailbox);
        }
        // ② 摘除索引：关闭后不再接受提交，邮箱没有存在意义（队列已排空、actor 已 detach，
        // 剩余只是每个邮箱百来字节的空壳；2 万 actor 约 4~6MB）。
        // 竞态安全性：提交侧先过 closed() 检查；若某次提交已越过该检查，它会 putIfAbsent 一个新邮箱，
        // 随后 scheduleMailbox 看到 active=false 会把该邮箱的消息立即失败（不会悬挂），
        // 代价只是多一个待 GC 的邮箱对象。
        mailboxMap.clear();
    }

    /**
     * {@code AutoCloseable} 语义：我按默认超时（{@link ActorRuntimeDefaults#GRACEFUL_SHUTDOWN_TIMEOUT_MS}）
     * 执行优雅关闭；幂等（重复调用无副作用），且<b>不可逆</b>（关闭后的实例不会被复用，
     * {@link ActorManager} 发现实例已关闭会为该档位重建一个新实例）。
     * <p>
     * 为什么实现 {@code AutoCloseable}：本类确实持有需要释放的资源（一个 dispatcher 线程 +
     * watchdog / 回收两个定时任务 + 一组邮箱）。实现该接口让"单测与短生命周期场景"能用
     * try-with-resources 保证释放：
     * <pre>{@code
     * ActorRuntimeSettings settings = ...;      // 见 ActorRuntimeSettings 的字段说明
     * try (ActorRuntime runtime = ActorRuntime.create(settings)) {
     *     runtime.submit("demo:task:1", () -> { ... });
     * }   // 离开作用域自动优雅关闭
     * }</pre>
     * <p>
     * <b>生产代码不要把这个运行时放进 try-with-resources</b>，两个原因：
     * <ul>
     *   <li>它是<b>进程级长生命周期资源</b>（每个档位一个），随请求/方法作用域关闭等于把玩法停掉；</li>
     *   <li>{@code close()} 会<b>阻塞到最长默认超时</b>（等待"必须消费"的消息排空），
     *       在请求线程里不可控。生产应显式调用 {@link #shutdownGracefully(long)} 并自己给超时。</li>
     * </ul>
     * 另外：只实现 {@link AutoCloseable} 而不是 {@link java.io.Closeable} —— 后者是"IO 资源"语义
     * （{@code close} 声明 {@link java.io.IOException}），本类不做 IO，用它反而误导。
     */
    @Override
    public void close() {
        shutdownGracefully(ActorRuntimeDefaults.GRACEFUL_SHUTDOWN_TIMEOUT_MS);
    }

    /**
     * 本 runtime 是否已关闭。我明确它不可逆：关闭后不会再有"重新打开"。
     * <p>
     * 供 {@link ActorManager} 判断"该档位的 runtime 是否还可用"：不可用时它会重建一个新实例接管，
     * 而不是尝试复位本实例。
     * <p>
     * {@code public} 是为了满足 {@link ActorRuntimeObservabilityPort#isShutdown()}：
     * 接口方法不能收窄可见性（这是把协作者拆出去时唯一的代价，与
     * {@link #tryRemoveMailbox(ActorMailbox, long)} 那两处同理）—— 本类仍是包内可见，
     * 对外部业务不可见。
     */
    @Override
    public boolean isShutdown() {
        return shutdownStarted.get();
    }

    /**
     * 一次 mailbox 获取结果。我把"实例"与"是否本次新建"一起返回，好让调用方只在新建时做初始化。
     * <p>
     * 用 record 而不是"返回 null 表示已存在"之类的约定：null 语义在本包内已被"邮箱已退休"占用，
     * 混用会让调用方必须记住两套约定。
     */
    private record MailboxAcquire(ActorMailbox mailbox, boolean created) {
        private static MailboxAcquire created(ActorMailbox mailbox) {
            return new MailboxAcquire(mailbox, true);
        }

        private static MailboxAcquire existing(ActorMailbox mailbox) {
            return new MailboxAcquire(mailbox, false);
        }
    }


}
