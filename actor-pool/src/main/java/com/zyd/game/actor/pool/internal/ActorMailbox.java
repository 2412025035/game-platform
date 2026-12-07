package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorAction;
import com.zyd.game.actor.pool.ActorFactory;
import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorMessage;
import com.zyd.game.actor.pool.ActorQuery;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ActorTask;
import com.zyd.game.actor.pool.ManagedActor;
import com.zyd.game.actor.pool.PassivationOutcome;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 单个 actor 的邮箱。我把"有界队列 + 串行执行状态 + 背压 + 回收/passivation 状态"都放在这一个类里 —— 它们被 5 条路径共享，拆分反而更容易漏同步。
 * <p>
 * 为什么单独成类：{@link ActorRuntime} 的职责是"跨 actor 的调度"（ready 队列、并发窗口、dispatcher、
 * 回收扫描），而邮箱的职责是"单个 actor 的串行与背压"。两者原来挤在一个 2000+ 行的类里，
 * 阅读时必须来回跳；拆分后各自只关心自己的不变量。
 * <p>
 * 与调度器的关系：邮箱<b>不自己调度</b>，需要调度时通过 {@code owner} 回调
 * （{@link ActorRuntime#scheduleMailbox}），需要最终摘除时回调 {@link ActorRuntime#tryRemoveMailbox}。
 * 这层回调是刻意的：邮箱的"可回收判定"与"摘除"必须和提交路径在<b>同一把锁</b>（本类
 * {@link #submitLock}）内完成，而锁的持有者就是邮箱自己，因此判定放在本类、摘除动作放在运行时。
 * <p>
 * 并发约定（改动前务必理解）：
 * <ul>
 *   <li><b>同一 actor 串行</b>：由 {@code running} 的 CAS + 中央 ready 队列共同保证；
 *       执行线程是共享工作线程池的平台线程，但同一邮箱同时只会有一个在执行；</li>
 *   <li><b>提交与回收互斥</b>：{@code submitLock} 同时保护"入队 + 请求调度"与"回收判定 + 摘除"；</li>
 *   <li><b>背压</b>：队列满即拒绝（{@link OfferResult#FULL}），绝不无界缓冲；</li>
 *   <li><b>状态字段</b>：{@code actor} / passivation 相关字段的读写线程见各字段注释，不要想当然。</li>
 * </ul>
 */
public final class ActorMailbox {
    /**
     * mailbox 对应的 actor 唯一标识。我用它做索引摘除与日志定位。
     */
    private final String actorId;
    /**
     * 该 actor 首次创建时绑定的生命周期策略。我在创建期定死它，运行期不再变。
     */
    private final ActorLifecyclePolicy lifecyclePolicy;
    /**
     * 该 actor 首次创建时绑定的邮箱容量。我同样在创建期定死，避免运行中扩容带来的不一致。
     */
    private final int mailboxCapacity;
    /**
     * actor 本地消息队列（同 actor 串行）。我用有界队列做背压：满了就拒绝提交。
     * <p>
     * <b>为什么是 {@link ArrayDeque} 而不是 {@code LinkedBlockingQueue}</b>（Phase 4.3 实测）：
     * 本邮箱的访问模式已经天然分了角色 —— 生产者全在 {@link #submitLock} 内、消费者是单线程
     * （同一 actor 串行），所以 LBQ 自带的两把锁 + 每元素一个 Node 都是多余的。改成
     * {@code ArrayDeque} 后<b>所有访问都在 {@code submitLock} 内</b>，消费端一次取一批
     * （见 {@link #takeSliceBatch()}），热路径上省掉每元素一次节点分配与一次额外加锁。
     * <p>
     * 容量不靠容器自身，而是入队前显式判 {@code size() >= mailboxCapacity}（见 {@link #enqueueLocked}），
     * 语义与原来的有界 LBQ 一致。
     */
    private final ArrayDeque<PendingItem> queue;
    /**
     * 时间片批量取出的复用缓冲。只在<b>执行线程</b>上读写（同一 actor 串行 → 不会并发），
     * 因此不需要加锁，也不必每片新分配一个集合（那是 spread 模式下每消息一次的 GC 压力）。
     */
    private PendingItem[] sliceBatch = new PendingItem[0];
    /** 本片实际取出的条数（{@link #sliceBatch} 长度可能大于它）。 */
    private int sliceBatchLen;
    // running=true 表示该 actor 正在执行或已进入调度流程 —— 我用它保证同 actor 串行。
    private final AtomicBoolean running = new AtomicBoolean(false);
    // inReadyQueue=true 表示已在中央 ready 队列中，我用它防止重复入队。
    private final AtomicBoolean inReadyQueue = new AtomicBoolean(false);
    // overflowQueued=true 是我加的补偿标记：ready 队列满时靠它稍后回填，而不是丢消息。
    private final AtomicBoolean overflowQueued = new AtomicBoolean(false);
    /**
     * 提交互斥锁。我用它保证"消息入队 + 调度请求"与"回收判定 + 映射摘除"原子互斥 —— 否则提交可能落进已摘除的邮箱。
     * <p>
     * 使用显式 {@link ReentrantLock} 而不是 synchronized 语句：加解锁边界可以写成
     * 精确的 lock/try-finally 结构，且锁对象可被回收线程直接引用而不依赖隐式监视器。
     */
    private final ReentrantLock submitLock = new ReentrantLock();
    /**
     * 最近一次活跃时间（入队或执行）。我用它做空闲回收判定。
     * <p>
     * 仅“空闲回收”策略会读取，因此仅该策略下才会被 touch() 维护。
     */
    private final AtomicLong lastActiveMillis = new AtomicLong(System.currentTimeMillis());
    /**
     * 是否需要维护 {@code lastActiveMillis}。我按策略决定：只有会读它的策略才值得付那次原子写。
     * （见 {@link ActorLifecyclePolicy#needsLastActiveMillis()}）。
     */
    private final boolean trackLastActiveMillis;
    /**
     * 模块级并发许可闸门（许可 + 区间峰值）。我在创建 mailbox 时绑定，之后不变。
     * <p>
     * 语义：<b>限制"同一模块同时执行的邮箱（时间片）数"</b>，由 dispatcher 在派发前 tryAcquire、
     * 执行收尾 release（见 {@link #tryAcquireModulePermit()}）。粒度是"一整片"而不是"单条消息"——
     * 这样等待不占并发窗口，代价是同模块的两个邮箱不会交替执行同一片里的不同消息（对串行语义无影响，
     * 因为同 actor 本来就串行，跨 actor 之间本来也没有顺序保证）。
     * <p>
     * 类型是 {@link ModulePermitGate} 而不是裸 {@code Semaphore}：闸门顺带记录<b>区间峰值</b>，
     * 否则 60 秒一次的瞬时采样看不到微秒级的消息（详见 {@link ModulePermitGate} 的类注释）。
     * 峰值更新就发生在 {@link #tryAcquireModulePermit()} 里，热路径上只多一次
     * {@code AtomicInteger.accumulateAndGet}，没有额外分配与加锁。
     */
    private final ModulePermitGate modulePermit;
    /**
     * 本邮箱当前是否登记在该模块的等待队列里（Phase 3）。
     * <p>
     * 它必须计入 {@link #isBusy()}：等待中的邮箱既没在跑、也没在 ready 队列、队列可能为空，
     * 但它<b>确实还有工作要做</b>（等一个模块名额）。漏算会让回收线程把它当空闲摘掉，
     * 也会让关服的"必须消费是否排空"提前收敛。
     */
    private final AtomicBoolean inModuleWaitQueue = new AtomicBoolean(false);
    /**
     * 业务 actor 工厂。我用 null 表示无状态 actor：回收时直接摘除，零额外开销。
     */
    private final ActorFactory<?> actorFactory;
    /**
     * 所属运行时。邮箱需要调度与最终摘除时回调它，所以我不把调度逻辑复制到邮箱里。
     * <p>
     * 反向依赖（邮箱 → 运行时）是有意的：回调点只有两个，且都需要运行时的全局状态
     * （ready 队列、mailboxMap）。放在这里比让运行时"从外部猜邮箱内部状态"更可靠。
     */
    private final ActorRuntime owner;
    /**
     * 是否已被回收线程摘除。写只在 {@code submitLock} 下发生（与提交、摘除互斥）；
     * 读允许无锁（{@link #isRetired()} 被关服/卸载的补投循环每 20ms 在锁外调用）。
     * <p>
     * 因此它必须是 {@code volatile}：原来的普通字段存在「写在线程 A（持锁）、读在线程 B（不持锁）」
     * 的数据竞争，JMM 不保证 B 能看到 A 的新值 —— 后果是补投循环可能对一个已摘除的邮箱继续投递。
     * 写频率极低（邮箱一生只写一次），加到 {@code volatile} 的代价可以忽略。
     */
    private volatile boolean retired;
    /**
     * 业务 actor 实例。我让它懒创建：首次处理消息前才建，避免空 actor 占内存。
     * <p>
     * {@code null} 表示"尚无状态"：可能还未处理过任何消息，或 {@code onCreate} 失败。
     * 仅在<b>执行线程</b>（actor 串行上下文）中写入；回收线程会读取它来判断是否需要 passivation。
     */
    private volatile ManagedActor actor;
    /**
     * 是否已投递过 passivation。我用它避免回收扫描每轮重复投递。
     * 由回收线程在 {@code submitLock} 内置位，由执行线程在处理完 passivation 后清除。
     */
    private volatile boolean passivationRequested;
    /**
     * passivation 重试时间点。{@code RETRY_LATER} 之后我按退避门槛压住重投，未到点不重试。
     */
    private volatile long passivationRetryAtMillis;
    /**
     * passivation 连续失败次数。我只让执行线程维护它，避免多线程写同一个计数。
     */
    private int passivationFailures;
    /**
     * 是否已批准最终销毁。我按 passivation 返回 DESTROY 置位，收尾时据此决定要不要摘除。
     * <p>
     * volatile：执行线程在消费 passivation 时置位，提交线程在 {@link #offer} 中作废它。
     * "新业务消息到达即作废待执行的销毁"是本模块的硬性语义，防止把刚产生状态变更的 actor 摘掉。
     */
    private volatile boolean passivationApproved;
    /**
     * 状态是否已被一次成功的 passivation 保存过。我把它做成<b>粘性标记</b>：保存过就不该再当"未保存"处理。
     * <p>
     * 与 {@code passivationApproved} 的区别：后者是"批准本次销毁"的瞬时标记，会立刻被
     * {@code finalizePassivation} 消费掉；而"这个 actor 的状态已经落库了"需要在之后仍然可判定 ——
     * 模块卸载判断"能不能安全摘除"、关服判断"还需要不需要再 passivate 一次"都依赖它（见
     * {@link #canRemoveQuietly()} 与 {@link #requestShutdownPassivation()}）。
     * <p>
     * 失效条件：任何新的业务消息/任务入队（{@link #offer}）都会把它清掉 —— 新消息可能产生尚未保存的新状态。
     */
    private volatile boolean stateSavedByPassivation;
    /**
     * 当前时间片的开始时间。我用 0 表示没在执行，并且只让执行线程写、看门狗读。
     */
    private volatile long sliceStartedAtMillis;
    /**
     * 上次打印"慢消息告警"的时间。我用它做告警限流，0 表示从未告警过。
     */
    private volatile long slowSliceWarnedAtMillis;
    /**
     * 上次打印"邮箱满"告警的时间（毫秒）；0 = 从未告警。我只在 {@code submitLock} 内读写。
     * <p>
     * 与 {@link #slowSliceWarnedAtMillis} 不同：那个由看门狗（另一线程）读，所以是 volatile；
     * 这个只有提交路径（持锁）读写，普通字段足够 —— 加 volatile 只会给提交热路径多一次屏障。
     */
    private long mailboxFullWarnedAtMillis;
    /**
     * 自上次"邮箱满"告警以来被抑制的拒绝次数。我只在 {@code submitLock} 内读写，随下一次告警一起打出来。
     */
    private int suppressedFullWarnings;

    ActorMailbox(
            ActorRuntime owner,
            String actorId,
            ActorLifecyclePolicy lifecyclePolicy,
            int mailboxCapacity,
            ModulePermitGate modulePermit,
            ActorFactory<?> actorFactory
    ) {
        this.owner = owner;
        this.actorId = actorId;
        this.lifecyclePolicy = lifecyclePolicy == null ? ActorLifecyclePolicy.ALWAYS_ALIVE : lifecyclePolicy;
        // 策略在整个邮箱生命周期内不变，所以我只在构造时问一次"要不要维护活动时间戳"。
        // 不需要时（例如永久保活）提交热路径上的那次原子写可以完全省掉。
        this.trackLastActiveMillis = this.lifecyclePolicy.needsLastActiveMillis();
        this.mailboxCapacity = Math.max(1, mailboxCapacity);
        this.queue = new ArrayDeque<>();
        this.modulePermit = modulePermit;
        this.actorFactory = actorFactory;
    }

    /**
     * actor 唯一标识。我用它做索引摘除与日志定位。
     */
    String actorId() {
        return actorId;
    }

    /**
     * 尝试把本邮箱标记为"已入 ready 队列"。我用 CAS：已在队列中时返回 false，避免重复入队。
     */
    boolean tryMarkEnqueued() {
        return inReadyQueue.compareAndSet(false, true);
    }

    // ------------------------------------------------------------------
    // 调度器的触点：我要求运行时只通过下面这些方法读写邮箱的调度/回收状态，不直接碰字段。
    // 刻意不暴露字段：这些状态（running / inReadyQueue / overflowQueued / retired）
    // 各自有明确的"何时可改"约束，散落成公开字段后很容易被误用。
    // ------------------------------------------------------------------

    /**
     * 清除"已入 ready 队列"标记。我在入队失败或出队时调用它，否则邮箱会被永久认为在队列里。
     */
    void clearEnqueued() {
        inReadyQueue.set(false);
    }

    /**
     * 本邮箱当前是否在 ready 队列中。我把它做成只读判断，供调度与观测共用。
     */
    boolean isEnqueued() {
        return inReadyQueue.get();
    }

    /**
     * 尝试把本邮箱登记到溢出队列。我用 CAS：已登记时返回 false，避免重复登记。
     */
    boolean tryMarkOverflowQueued() {
        return overflowQueued.compareAndSet(false, true);
    }

    /**
     * 从溢出队列取出时清除登记标记。我用 CAS：已被别人取走时返回 false，避免两个线程都去回填。
     */
    boolean clearOverflowQueued() {
        return overflowQueued.compareAndSet(true, false);
    }

    /**
     * 标记"本邮箱当前没有执行线程在跑"。我在执行收尾与提交失败时调用它。
     */
    void markIdle() {
        running.set(false);
    }

    /**
     * 队列里是否还有待处理项。我用它判断"还能不能继续消费"。
     * <p>
     * {@code queue} 是 {@link ArrayDeque}（非线程安全），所有访问都在 {@code submitLock} 内；
     * 本方法会被执行线程与调度/关服线程调用，所以这里必须自己进锁（{@code ReentrantLock} 可重入，
     * 已在锁内的调用点不会重复加锁出错）。
     */
    boolean hasPending() {
        submitLock.lock();
        try {
            return !queue.isEmpty();
        } finally {
            submitLock.unlock();
        }
    }

    /**
     * 该邮箱的生命周期策略是否要求回收。我用它决定"要不要启动回收线程"。
     */
    boolean wantsRecycling() {
        return lifecyclePolicy.isRecycleEnabled();
    }

    /**
     * 记录时间片开始。我让看门狗据此判断"消息体是不是卡住了"。
     */
    void markSliceStarted() {
        sliceStartedAtMillis = System.currentTimeMillis();
    }

    /**
     * 记录时间片结束。我清掉开始时间，看门狗据此跳过空闲邮箱。
     */
    void markSliceFinished() {
        sliceStartedAtMillis = 0L;
    }

    /**
     * 当前时间片的开始时间。我用 0 表示没有在执行，判断只有一处。
     */
    long sliceStartedAtMillis() {
        return sliceStartedAtMillis;
    }

    /**
     * 慢消息告警限流。我让同一 actor 在 {@code intervalMillis} 内只放行一次告警，避免刷屏。
     *
     * @return true 表示本次允许告警
     */
    boolean tryMarkSlowSliceWarned(long nowMillis, long intervalMillis) {
        long lastWarned = slowSliceWarnedAtMillis;
        if (lastWarned != 0L && nowMillis - lastWarned < intervalMillis) {
            return false;
        }
        slowSliceWarnedAtMillis = nowMillis;
        return true;
    }

    /**
     * 非阻塞获取模块级并发许可。我用非阻塞：拿不到就让位，不在 dispatcher 线程上等。
     * <p>
     * 由 dispatcher 在取到窗口许可<b>之前</b>调用：拿不到就说明该模块正在跑的邮箱已达额度，
     * 此时不能占着窗口许可干等（那会让热点模块把整个窗口占满，导致其它模块的消息排队）。
     *
     * @return true 表示已持有（或该邮箱未绑定模块许可）
     */
    boolean tryAcquireModulePermit() {
        return modulePermit == null || modulePermit.tryAcquire();
    }

    /**
     * 取模块许可；拿不到就登记到该模块的等待队列（Phase 3）。
     * <p>
     * 与 {@link #tryAcquireModulePermit()} 的区别：失败时<b>不 park、不回 ready 队列</b>，
     * 而是把本邮箱挂到 {@link ModulePermitGate} 的等待队列；模块许可 <b>release 时</b>会弹出一个
     * 等待者并重新入 ready 队列（见 {@link #wakeFromModuleWaitQueue()}）。
     * 这样等待既不占 ready 队列、也不占并发窗口，而且不会 1ms 睡一下拖慢同 runtime 的其它模块。
     *
     * @return true 表示已持有许可（可继续派发）；false 表示已登记等待队列（本次让出）
     */
    boolean acquireModulePermitOrPark() {
        if (modulePermit == null) {
            return true;
        }
        if (modulePermit.tryAcquire()) {
            return true;
        }
        if (!inModuleWaitQueue.compareAndSet(false, true)) {
            // 已在等待队列（理论上 dispatcher 不会重复派发同一邮箱，留作防御）。
            return false;
        }
        // 锁内二次获取：若期间许可被归还，这里直接拿到、不必入队（避免丢唤醒）。
        if (modulePermit.tryAcquireOrPark(this)) {
            inModuleWaitQueue.set(false);
            return true;
        }
        return false;
    }

    /**
     * 被模块许可释放方唤醒：清等待标记并重新入 ready 队列。
     * <p>
     * 只在 {@link ModulePermitGate#releaseAndPollWaiter()} 之后调用；若本邮箱已退休或 runtime 已关闭，
     * 直接放弃（关闭路径会统一 fail 残留消息）。
     */
    void wakeFromModuleWaitQueue() {
        if (!inModuleWaitQueue.compareAndSet(true, false)) {
            return;
        }
        if (retired || !owner.isActive()) {
            return;
        }
        owner.scheduleMailbox(this);
    }

    /**
     * 模块是否还有富余许可、且没有等待者。给自续跑做只读判定（见 {@code canSelfContinueNow}）。
     */
    boolean hasSpareModulePermit() {
        return modulePermit == null || modulePermit.hasSparePermit();
    }

    /**
     * 归还模块级并发许可，并唤醒一个同模块的等待邮箱。
     * <p>
     * 我要求"归还 + 唤醒"成对：漏唤醒会让等待者永久沉睡（它已不在 ready 队列、也没有别的事件把它拉回来）。
     */
    void releaseModulePermit() {
        if (modulePermit == null) {
            return;
        }
        ActorMailbox next = modulePermit.releaseAndPollWaiter();
        if (next != null) {
            next.wakeFromModuleWaitQueue();
        }
    }

    /**
     * 邮箱是否"仍活跃"。我按"正在执行、已在 ready 队列、在溢出队列、还有积压"四条一起判。
     * <p>
     * 两个调用点必须用同一口径，否则会出现"回收判定认为空闲、关服排空判定认为已空"这类不一致：
     * <ul>
     *   <li>{@link #canRecycle(long)}：活跃的邮箱不可回收（否则会把正在跑的 actor 摘掉）；</li>
     *   <li>{@link ActorMailboxInventory#hasMustConsumePendingWork()}：关服要等这些邮箱把已受理的消息消费完
     *       —— 只看"队列里还有没有元素"是不够的：执行线程已经把消息 poll 出队、但还没走完
     *       "登记必须消费计数"的那几步，此刻队列是空的，关闭流程会误判为"已排空"并提前收敛。</li>
     * </ul>
     */
    boolean isBusy() {
        return running.get() || inReadyQueue.get() || overflowQueued.get() || inModuleWaitQueue.get()
                || !queueIsEmpty();
    }

    /**
     * 队列是否为空（线程安全版）。{@code queue} 是非线程安全的 {@link ArrayDeque}，
     * 而 {@link #isBusy()} 会被执行线程、回收线程、关服线程同时调用，所以这里统一进锁。
     */
    private boolean queueIsEmpty() {
        submitLock.lock();
        try {
            return queue.isEmpty();
        } finally {
            submitLock.unlock();
        }
    }

    /**
     * 是否已批准销毁。我让执行收尾据此决定要不要尝试最终摘除。
     */
    boolean isPassivationApproved() {
        return passivationApproved;
    }

    /**
     * 在提交锁内完成"可回收判定 + 摘除索引 + 标记 retired"。我要求三步在同一把锁里，缺一步就会漏提交。
     *
     * @param ignoreLifecyclePolicy true 表示<b>生命周期策略不参与判定</b>（模块卸载/强制摘除用）：
     *                              只要邮箱不被占用、且状态已安全保存（或本就没有状态）即可摘除。
     *                              false 表示走常规回收判定（{@link #canRecycle(long)}）。
     * @return true 表示本次真的摘除了本邮箱
     */
    boolean tryRemove(IndexRemoval removal, long nowMillis, boolean ignoreLifecyclePolicy) {
        submitLock.lock();
        try {
            if (retired) {
                return false;
            }
            if (ignoreLifecyclePolicy ? !canRemoveQuietly() : !canRecycle(nowMillis)) {
                return false;
            }
            // 我先摘索引再置 retired：提交线程一旦看到 retired，索引必然已清干净。
            if (!removal.removeFromIndex(this)) {
                return false;
            }
            markRetired();
            return true;
        } finally {
            submitLock.unlock();
        }
    }

    /**
     * <b>危险动作</b>：不要求"状态已保存"的强制摘除。我把它与常规摘除分开，让调用方必须显式选择丢状态。
     * <p>
     * 与 {@link #tryRemove(IndexRemoval, long, boolean)} 的区别只有一个：<b>放弃状态保护</b>。
     * 仍然要求邮箱不被占用 —— 否则会打断正在执行的消息。
     */
    boolean tryDiscard(IndexRemoval removal) {
        submitLock.lock();
        try {
            if (retired || isBusy()) {
                return false;
            }
            if (!removal.removeFromIndex(this)) {
                return false;
            }
            markRetired();
            return true;
        } finally {
            submitLock.unlock();
        }
    }

    /**
     * <b>摘除的唯一出口</b>：置 {@code retired} 并通知 runtime。我把"置标记"与"通知"绑在一起，
     * 由这次通知维护）。
     * <p>
     * 为什么抽成一个方法：摘除有<b>三条</b>路径（回收扫描、模块卸载、强制丢弃），
     * 它们都必须做同样两件事。把"置标记"和"通知"绑在一起，是为了让
     * "新增一条摘除路径"不会只做其中一件 —— 漏掉通知的后果不是崩溃，而是
     * 那个计数<b>偏大</b>（多扫几轮，无害）；但反过来如果有人只补了通知没补标记，
     * 后果才是提交落进已摘除的邮箱。两者绑在一起时，读代码的人只有一个地方要看。
     * <p>
     * 必须在 {@code submitLock} 内调用（调用点都在锁内，且都在索引摘除成功之后）。
     */
    private void markRetired() {
        retired = true;
        // 退休的邮箱不能留在模块等待队列里：否则它永远占着一个"等待者"位置、
        // 每次 release 都会把它取出来唤醒（而它已 retired，wake 会直接放弃），白白消耗唤醒。
        if (modulePermit != null) {
            modulePermit.removeWaiter(this);
        }
        inModuleWaitQueue.set(false);
        owner.onMailboxRetired(this);
    }

    /**
     * "可以安全摘除"（不看生命周期策略）的判定。我给模块卸载这类强制摘除用它，
     * <ul>
     *   <li>邮箱不被占用（无积压、未在运行、不在调度队列中）；</li>
     *   <li>状态已安全保存：没有 actor（无状态模块），或刚经历过一次批准销毁的 passivation；
     *       若 passivation 返回了 {@code RETRY_LATER}（落库失败），这里会拒绝摘除 ——
     *       宁可"卸载未完成"，也不能让卸载变成丢数据的理由。</li>
     * </ul>
     */
    private boolean canRemoveQuietly() {
        return !isBusy() && (actor == null || stateSavedByPassivation);
    }

    /**
     * 提交有返回值消息。我按 actorId 入队，future 由消息体执行完兑现。
     * <p>
     * 时序：加锁 -> 入队 -> 尝试调度 -> 解锁 -> 返回 future。
     * <p>
     * 全程持有 {@code submitLock}：保证消息入队与回收判定互斥。
     *
     * @return 邮箱已被回收时返回 null，调用方需重新获取邮箱后重试。
     */
    <R> CompletableFuture<R> submit(ActorMessage<R> message) {
        ActorShutdownDisposition shutdownDisposition = ActorShutdownDisposition.normalize(message.shutdownDisposition());
        CompletableFuture<R> future = new CompletableFuture<>();
        OfferResult result = offer(new PendingMessage<>(message, future, shutdownDisposition), "message");
        if (result == OfferResult.CLOSED) {
            future.completeExceptionally(closedException());
            return future;
        }
        if (result == OfferResult.RETIRED) {
            return null;
        }
        if (result == OfferResult.FULL) {
            future.completeExceptionally(new MailboxFullException(fullReason()));
        }
        return future;
    }

    /**
     * 提交无返回值任务。我给"只要副作用"的调用点一个不必写 {@code return null} 的入口。
     *
     * @return false 表示邮箱已被回收，调用方需重新获取邮箱后重试。
     */
    boolean submit(ActorTask task) {
        ActorShutdownDisposition shutdownDisposition = ActorShutdownDisposition.normalize(task.shutdownDisposition());
        OfferResult result = offer(new PendingTask(task, shutdownDisposition), "task");
        if (result == OfferResult.CLOSED) {
            throw closedRejection();
        }
        if (result == OfferResult.RETIRED) {
            return false;
        }
        if (result == OfferResult.FULL) {
            throw new MailboxFullException(fullReason());
        }
        return true;
    }

    /**
     * 提交无返回值任务，<b>显式关闭语义</b>。模块入口走这条路径，我要求调用点表态。
     */
    boolean submit(Runnable action, ActorShutdownDisposition shutdownDisposition) {
        OfferResult result = offer(
                new PendingTask(action, ActorShutdownDisposition.normalize(shutdownDisposition)),
                "task"
        );
        if (result == OfferResult.CLOSED) {
            throw closedRejection();
        }
        if (result == OfferResult.RETIRED) {
            return false;
        }
        if (result == OfferResult.FULL) {
            throw new MailboxFullException(fullReason());
        }
        return true;
    }

    /**
     * 提交有返回值消息，<b>显式关闭语义</b>。模块入口走这条路径，我同样要求调用点表态。
     */
    <R> CompletableFuture<R> submit(Supplier<R> action, ActorShutdownDisposition shutdownDisposition) {
        CompletableFuture<R> future = new CompletableFuture<>();
        OfferResult result = offer(
                new PendingMessage<>(action, future, ActorShutdownDisposition.normalize(shutdownDisposition)),
                "message"
        );
        if (result == OfferResult.CLOSED) {
            future.completeExceptionally(closedException());
            return future;
        }
        if (result == OfferResult.RETIRED) {
            return null;
        }
        if (result == OfferResult.FULL) {
            future.completeExceptionally(new MailboxFullException(fullReason()));
        }
        return future;
    }

    /**
     * 提交操作型消息（有状态 actor）。我让框架注入实例，业务只写"做什么"。
     *
     * @return false 表示邮箱已被回收，调用方需重新获取邮箱后重试。
     */
    boolean submitAction(
            ActorAction<ManagedActor> action,
            ActorShutdownDisposition shutdownDisposition
    ) {
        OfferResult result = offer(new PendingActorAction(action, shutdownDisposition), "action");
        if (result == OfferResult.CLOSED) {
            throw closedRejection();
        }
        if (result == OfferResult.RETIRED) {
            return false;
        }
        if (result == OfferResult.FULL) {
            throw new MailboxFullException(fullReason());
        }
        return true;
    }

    /**
     * 提交查询型消息（有状态 actor）。我要求结果不可变，避免状态逃逸。
     *
     * @return 邮箱已被回收时返回 null，调用方需重新获取邮箱后重试。
     */
    <R> CompletableFuture<R> submitQuery(
            ActorQuery<ManagedActor, R> query,
            ActorShutdownDisposition shutdownDisposition
    ) {
        CompletableFuture<R> future = new CompletableFuture<>();
        OfferResult result = offer(new PendingActorQuery<>(query, future, shutdownDisposition), "query");
        if (result == OfferResult.CLOSED) {
            future.completeExceptionally(closedException());
            return future;
        }
        if (result == OfferResult.RETIRED) {
            return null;
        }
        if (result == OfferResult.FULL) {
            future.completeExceptionally(new MailboxFullException(fullReason()));
        }
        return future;
    }

    /**
     * 有界入队（<b>必须在 {@code submitLock} 内调用</b>）。
     * <p>
     * 容量由这里显式判：{@code ArrayDeque} 本身无界，直接 {@code addLast} 会退化成无界缓冲 ——
     * 那正是背压要防的方向（过载时内存涨到 OOM，而表面一切正常）。
     *
     * @return true 表示已入队；false 表示队列已满（调用方按背压拒绝）
     */
    private boolean enqueueLocked(PendingItem item) {
        if (queue.size() >= mailboxCapacity) {
            return false;
        }
        queue.addLast(item);
        return true;
    }

    /**
     * 统一的入队 + 请求调度入口。我把这两步收在一处，避免各条提交路径自己拼。
     * <p>
     * 全程持有 {@code submitLock}：保证「消息入队 + 调度请求」与「回收判定 + 映射摘除」原子互斥。
     * <p>
     * <b>为什么要在锁内复核「还在不在接收」（{@link OfferResult#CLOSED}）</b>：调用方
     * {@code ActorRuntime} 在进入本方法前已经过一次 {@code closed()} 快路径检查，但那次检查与这里的
     * 入队之间没有同步。若此时另一线程并发执行 {@code forceShutdown()}，就会出现「提交线程已越过关闭检查、
     * 恢复后把消息塞进一个正在被强制收敛的邮箱」的竞态 —— 而 {@code forceShutdown()} 已经清空过队列、
     * {@code running} 可能还是 true，于是这条消息既不执行也不 fail，调用方的 {@code CompletableFuture}
     * 永久悬挂。在 {@code submitLock} 内复核 {@code accepting} 后：要么这次入队发生在
     * {@code forceShutdown()} 持锁之前（那条消息一定会被 {@code failAndRetireForClosedRuntime()} 失败掉），
     * 要么发生在之后（此处直接返回 {@code CLOSED} 快速失败）。两条路径都不会悬挂。
     *
     * @return {@link OfferResult#CLOSED}（runtime 已停止接收）、{@link OfferResult#RETIRED}（调用方换新邮箱重试）、
     * {@link OfferResult#FULL}（调用方按类型快速失败）、{@link OfferResult#ACCEPTED}
     */
    private OfferResult offer(PendingItem item, String kind) {
        submitLock.lock();
        try {
            // 先判「已停止接收」再判「已退休」：关闭期间必须直接快速失败，不能返回 RETIRED
            // 让调用方去重试（重试只会拿到同一个/下一个已关闭的邮箱，白转三次）。
            if (!owner.acceptingMessages()) {
                return OfferResult.CLOSED;
            }
            if (retired) {
                return OfferResult.RETIRED;
            }
            // 有新业务消息到达时我作废"已批准的销毁"：这条消息会产生新的状态变更，
            // 必须在下次 passivation 时被处理，不能被无声丢弃；同理作废"状态已保存"标记。
            passivationApproved = false;
            stateSavedByPassivation = false;
            if (!enqueueLocked(item)) {
                owner.onSubmissionRejected();
                warnMailboxFull(kind);
                return OfferResult.FULL;
            }
            touch();            // 首次入队或当前未运行时触发调度。
            requestSchedule();
            return OfferResult.ACCEPTED;
        } finally {
            submitLock.unlock();
        }
    }

    /**
     * 打"邮箱满"告警，但按 {@link ActorRuntimeDefaults#MAILBOX_FULL_WARN_INTERVAL_MS} 限流。
     * <p>
     * <b>为什么必须限流</b>：背压是<b>持续状态</b>而不是一次性事件（下游慢 → 队列一直满），
     * 每次拒绝都打一条 WARN 会把日志刷满、把真正的线索挤掉，而日志写入本身还在提交热路径上。
     * 被抑制的次数随下一条告警一起打出来，所以"这段时间拒绝了多少次"仍然可读；
     * 精确总数看 {@code ActorRuntimeObservability#rejectedSubmissions}。
     * <p>
     * 必须在 {@code submitLock} 内调用（两个限流字段都由该锁保护）。
     */
    private void warnMailboxFull(String kind) {
        long now = System.currentTimeMillis();
        if (!ActorRuntimeDefaults.shouldWarnMailboxFull(mailboxFullWarnedAtMillis, now)) {
            suppressedFullWarnings++;
            return;
        }
        int suppressed = suppressedFullWarnings;
        suppressedFullWarnings = 0;
        mailboxFullWarnedAtMillis = now;
        ActorLog.defaultLog.warn(
                "<ActorRuntime> actor mailbox full, reject {}, actorId={}, mailboxCapacity={},"
                        + " suppressedSinceLastWarn={}（同 actor 的满队列告警每 {}ms 至多一条；"
                        + "精确拒绝总数见 rejectedSubmissions 计数）",
                kind, actorId, this.mailboxCapacity, suppressed,
                ActorRuntimeDefaults.MAILBOX_FULL_WARN_INTERVAL_MS
        );
    }

    private String fullReason() {
        return String.format(
                "Actor mailbox is full, actorId=%s, mailboxCapacity=%d",
                actorId, this.mailboxCapacity
        );
    }

    /**
     * 请求一次"最后一次 passivation"。我让关服与模块卸载共用这一条，避免两套收尾逻辑。
     * <p>
     * 与 {@link #requestPassivation(long)} 的关键区别：<b>不看生命周期策略</b>。
     * 回收扫描用生命周期策略回答"这个 actor 现在该不该回收"，而关服/卸载问的是完全不同的问题 ——
     * "进程（或这个模块）要退出了，你有什么状态需要落库"。默认策略 {@code ALWAYS_ALIVE} 下回收器
     * 永远不会来问，若这里也走策略判定，等于让业务在关服时静默丢状态（这正是修复前的缺陷）。
     * <p>
     * 判定顺序（全部在 {@link #submitLock} 内）：
     * <ol>
     *   <li>已退休 → true（不必再处理）；</li>
     *   <li>已有 passivation 在途 → true（不重复投递）；</li>
     *   <li>状态已保存且当前空闲 → true（本轮目标已达成）；</li>
     *   <li>仍在上一次失败的退避窗口内 → false（稍后重试：节流而不是每 20ms 打一次依赖）；</li>
     *   <li>还没有 actor 实例 → false（现在投递只会"为了 passivation 造一个空 actor"，
     *       等它真被创建出来后再投）；</li>
     *   <li>正在执行或队列非空 → false（否则 passivation 会插到业务消息前面，
     *       可能保存到"变更之前"的快照）；</li>
     *   <li>投递 {@code PendingPassivation} → true。</li>
     * </ol>
     * 关键点：第 3 条不会把邮箱永久写死为"已保存" —— 任何新消息入队都会清掉该标记（见 {@link #offer}），
     * 于是它会在下一轮重新变成"需要保存"。
     *
     * @return true 表示"不必再处理"（已退休 / 已投递 / 在途 / 已保存且空闲）；false 表示稍后重试
     */
    boolean requestShutdownPassivation() {
        submitLock.lock();
        try {
            if (retired) {
                return true;
            }
            if (passivationRequested) {
                // 已有一条最终 passivation 在途时我不重复投递（等待中的调用方无需重试）。
                return true;
            }
            if (stateSavedByPassivation && !isBusy()) {
                // 状态已保存且没有新工作时，我认为该邮箱已达成"最后一次 passivation"的目标。
                return true;
            }
            if (System.currentTimeMillis() < passivationRetryAtMillis) {
                // 上次 passivation 失败且仍在退避窗口内时，我稍后重试而不是立刻重投。
                // 用退避节流而不是"每 20ms 重试一次"：既是保护依赖（落库），也避免日志风暴。
                return false;
            }
            if (!hasActor()) {
                // 还没有 actor 实例时我不投递：现在投只会"为了 passivation
                // 而创建一个空 actor"。返回 false 让调用方稍后重试：actor 可能马上就被创建出来
                // （这正是"邮箱已建、actor 未建"这个窗口的正确处理方式）。
                return false;
            }
            if (running.get() || !queue.isEmpty()) {
                return false;
            }
            if (!enqueueLocked(new PendingPassivation())) {
                return false;
            }
            passivationRequested = true;
            // 我不调用 touch()：与常规 passivation 一致，避免重置空闲/离线计时。
            requestSchedule();
            return true;
        } finally {
            submitLock.unlock();
        }
    }

    /**
     * 关服/卸载补投循环的<b>廉价预判</b>：这一轮还要不要问它。
     * <p>
     * 只读 volatile 字段、<b>不拿 {@link #submitLock}</b> —— 补投循环每 20ms 遍历一次全部"可能持有状态"的
     * 邮箱，2 万 actor 时若每次都进锁，光加解锁就是每秒百万级；而"已投递在途"与"状态已保存"的邮箱
     * 这一轮根本不需要再问（前者由 MUST_CONSUME 消息保证会被执行，后者目标已达成）。
     * <p>
     * <b>为什么"在途"可以跳过而不会漏保存</b>：passivation 是 MUST_CONSUME 消息，关闭循环的退出条件是
     * "没有必须消费的工作"；若它执行后返回 RETRY_LATER，执行线程会把 {@code passivationRequested}
     * 清回 false，下一轮预判自然又变成 true —— 所以跳过只省掉"这一轮"的锁，不会漏掉重试。
     * 同理，"状态已保存"的邮箱若之后又有消息入队（{@link #offer} 会清掉该标记），下一轮也会重新被问到。
     * <p>
     * 注意：它只是预判，真正的判定仍在 {@link #requestShutdownPassivation()} 的锁内。
     */
    boolean shutdownPassivationSettled() {
        return stateSavedByPassivation || passivationRequested;
    }

    /**
     * 该邮箱是否<b>可能持有状态</b>。我按"绑定了业务 actor 工厂"来判：有状态模块才需要 passivation。
     * <p>
     * 用于关服/模块卸载时确定"需要投递最后一次 passivation 的候选集合"：
     * 不能只看"当前有没有 actor 实例" —— 邮箱可能已经建好、而它的第一条消息还没执行，
     * 那个 actor 是在后面才被创建的（漏掉它就会丢状态）。
     */
    boolean mayHoldState() {
        return actorFactory != null;
    }

    /**
     * 请求一次 passivation。我要求它只做 O(1) 的"置标记 + 投递内部消息"，不在回收线程上做业务 IO。
     * <p>
     * 前置校验全部在 {@code submitLock} 内完成，其中 {@code canRecycle} 保证"静默 + 可回收"，
     * 避免把 passivation 消息投进一个正在被使用的 actor（那会导致活跃状态被误销毁）。
     *
     * @return true 表示本次已成功投递 passivation 请求
     */
    boolean requestPassivation(long nowMillis) {
        submitLock.lock();
        try {
            if (retired || passivationRequested) {
                return false;
            }
            if (nowMillis < passivationRetryAtMillis) {
                // 上一轮 passivation 返回 RETRY_LATER 且仍在退避窗口内，所以我这次跳过。
                return false;
            }
            if (!canRecycle(nowMillis)) {
                return false;
            }
            if (!enqueueLocked(new PendingPassivation())) {
                // 理论不可达：canRecycle 已要求队列为空；我留这条判断是为了万一。
                return false;
            }
            passivationRequested = true;
            // 这里我不调用 touch()：passivation 不该重置空闲/离线计时，
            // 重试节奏统一由 passivationRetryAtMillis 的退避控制。
            requestSchedule();
            return true;
        } finally {
            submitLock.unlock();
        }
    }

    /**
     * 请求调度当前 mailbox。我用 running 标记保证同一 actor 不会有两个执行线程。
     * <p>
     * 时序：仅在 running 从 false->true 成功时才真正入 ready 队列。
     */
    void requestSchedule() {
        if (!running.compareAndSet(false, true)) {
            return;
        }
        // running=true 代表已在运行或已入调度流程，我用它保证同 actor 串行。
        owner.scheduleMailbox(this);
    }

    /**
     * 懒创建业务 actor 实例。我保证 exactly-once：并发首次执行也只会建一个。
     * <p>
     * 只在<b>执行线程</b>（actor 串行上下文）中调用，因此天然 exactly-once，不需要加锁，
     * 也不会出现"预创建但被 putIfAbsent 丢弃"的多余实例。
     * <p>
     * 时序：读缓存 -> 无工厂则失败 -> 创建实例 -> <b>先 onCreate 再挂到字段</b> -> 返回实例。
     * 先执行 onCreate 再赋值，保证 onCreate 抛异常时状态不会被误认为已初始化，
     * 后续消息会重新尝试创建与初始化（工厂可能被再次调用）。
     *
     * @return actor 实例
     * @throws IllegalStateException 未绑定工厂、工厂返回 null，或实例创建/初始化失败；
     *                               cause 保留原始异常，便于调用方定位（由上层写入 future 或日志）
     */
    private ManagedActor ensureActor() {
        ManagedActor existing = actor;
        if (existing != null) {
            return existing;
        }
        if (actorFactory == null) {
            throw new IllegalStateException(
                    "stateful message submitted but no actor factory bound, actorId=" + actorId);
        }
        try {
            ManagedActor created = actorFactory.create(actorId);
            if (created == null) {
                throw new IllegalStateException(
                        "actor factory returned null, actorId=" + actorId);
            }
            created.onCreate();
            actor = created;
            return created;
        } catch (Throwable t) {
            throw new IllegalStateException("managed actor create failed, actorId=" + actorId, t);
        }
    }

    /**
     * 执行一条待处理项。需要 actor 时我先确保实例可用，失败就让这条消息快速失败，而不是悬挂。
     */
    private void runPending(PendingItem pending) {
        ManagedActor target = null;
        if (pending.requiresActor()) {
            try {
                target = ensureActor();
            } catch (Throwable t) {
                pending.fail(actorId, t);
                return;
            }
        }
        pending.run(actorId, target);
    }

    /**
     * 消费一个时间片。我按配额循环，并在结束时复位 running、释放许可。
     * <p>
     * 时序：最多处理 maxMessagesPerSchedule 条，避免热点 actor 长时间占用执行资源。
     * <p>
     * 异常路径：单条待处理项异常只打日志（有返回值的会异常完成 future），不影响后续消息消费。
     */
    void drainOneScheduleSlice() {
        takeSliceBatch();
        try {
            for (int i = 0; i < sliceBatchLen; i++) {
                PendingItem pending = sliceBatch[i];
                // 处理后立刻断开引用：缓冲是复用的，留着引用会把已执行的消息体多钉住一个时间片。
                sliceBatch[i] = null;
                processOne(pending);
            }
        } finally {
            sliceBatchLen = 0;
        }
    }

    /**
     * 在 {@code submitLock} 内一次性取出一批（最多 {@code maxMessagesPerSchedule} 条）到复用缓冲。
     * <p>
     * 消费者是单线程，所以"取一批 + 解锁后再执行"既保持同 actor 串行，又不会在执行消息体时占着
     * 提交锁（否则提交方会被业务耗时阻塞）。这比逐条 {@code poll} 少一次锁竞争：一整片只加一次锁。
     */
    private void takeSliceBatch() {
        submitLock.lock();
        try {
            int limit = owner.maxMessagesPerSchedule();
            int count = Math.min(limit, queue.size());
            sliceBatchLen = count;
            if (count == 0) {
                return;
            }
            if (sliceBatch.length < count) {
                sliceBatch = new PendingItem[count];
            }
            for (int i = 0; i < count; i++) {
                sliceBatch[i] = queue.removeFirst();
            }
        } finally {
            submitLock.unlock();
        }
    }

    /**
     * 执行单条待处理项。逻辑原样从旧 {@code drainOneScheduleSlice} 的循环体搬来：
     * 作废 passivation 标记、关闭期丢弃可丢消息、必须消费计数、执行、刷新活跃时间。
     */
    private void processOne(PendingItem pending) {
        if (!(pending instanceof PendingPassivation)) {
            // 执行任意业务消息都可能产生尚未落库的新状态，因此我无条件作废「已保存」粘性标记。
            // 这一条不能只写在「已批准销毁」分支里：passivation 与后续业务消息可能落在不同时间片，
            // 那时 passivationApproved 已被 finalizePassivation 清掉，若仍按旧条件判断，就会漏清
            // stateSavedByPassivation，导致随后关服/卸载误判「状态已保存」而把这条消息的变更一起丢掉。
            stateSavedByPassivation = false;
            if (passivationApproved) {
                // 已批准销毁之后又消费到新的业务消息时，我取消本次销毁：
                // 否则这些新消息产生的状态变更会在收尾摘除时被无声丢弃。
                passivationApproved = false;
                passivationRequested = false;
            }
        }
        if (!owner.acceptingMessages() && pending.isDiscardable()) {
            pending.fail(actorId, new RejectedExecutionException(ActorRuntimeDefaults.RUNTIME_DROPPED_EXCEPTION_MESSAGE));
            return;
        }
        boolean mustConsume = pending.isMustConsume();
        if (mustConsume) {
            owner.mustConsumeStarted();
        }
        try {
            runPending(pending);
        } finally {
            if (mustConsume) {
                owner.mustConsumeFinished();
            }
        }
        if (pending.refreshesActivity()) {
            touch();
        }
    }

    /**
     * runtime 关闭时清理该邮箱。我在这里快速失败残留消息，避免调用方悬挂到进程退出。
     * <p>
     * 时序：持锁把队列整体取出并清空，<b>出锁后</b>再逐条 fail。为什么不在锁内 fail：
     * {@code future.completeExceptionally} 会同步触发调用方的回调，回调里可能会再提交消息；
     * 持锁跑用户回调既扩大临界区，也埋下"回调 → 另一把锁"的交叉风险。取出再 fail 只多一次
     * 冷路径上的列表分配（关服时才发生）。
     */
    void failPendingForClosedRuntime() {
        List<PendingItem> drained = drainAllLocked();
        if (drained != null) {
            for (PendingItem pending : drained) {
                pending.fail(actorId, new IllegalStateException(ActorRuntimeDefaults.RUNTIME_CLOSED_MESSAGE));
            }
        }
        inReadyQueue.set(false);
        overflowQueued.set(false);
    }

    /**
     * 持锁把队列取空并返回（空队列返回 null，避免关服空转时也分配列表）。
     *
     * @return 被取出的条目；队列本来为空时返回 null
     */
    private List<PendingItem> drainAllLocked() {
        submitLock.lock();
        try {
            if (queue.isEmpty()) {
                return null;
            }
            List<PendingItem> drained = new ArrayList<>(queue.size());
            PendingItem pending;
            while ((pending = queue.pollFirst()) != null) {
                drained.add(pending);
            }
            return drained;
        } finally {
            submitLock.unlock();
        }
    }

    /**
     * 关闭时丢弃可舍弃消息。我只丢 {@code DISCARD_ON_SHUTDOWN} 的，其余照常消费。
     * <p>
     * 我在 {@code submitLock} 内按迭代顺序原地删除（{@code Iterator.remove} 不搬动保留元素，
     * 保持同 actor 的 FIFO），把被丢弃的收集起来、<b>出锁后再 fail</b>（同
     * {@link #failPendingForClosedRuntime()} 的理由：不在锁内跑用户回调）。
     */
    void dropDiscardablePending() {
        List<PendingItem> discarded = null;
        submitLock.lock();
        try {
            Iterator<PendingItem> iterator = queue.iterator();
            while (iterator.hasNext()) {
                PendingItem pending = iterator.next();
                if (pending.isDiscardable()) {
                    iterator.remove();
                    if (discarded == null) {
                        discarded = new ArrayList<>();
                    }
                    discarded.add(pending);
                }
            }
        } finally {
            submitLock.unlock();
        }
        if (discarded != null) {
            for (PendingItem pending : discarded) {
                pending.fail(actorId, new RejectedExecutionException(ActorRuntimeDefaults.RUNTIME_DROPPED_EXCEPTION_MESSAGE));
            }
        }
    }

    boolean hasMustConsumePending() {
        submitLock.lock();
        try {
            for (PendingItem pending : queue) {
                if (pending.isMustConsume()) {
                    return true;
                }
            }
            return false;
        } finally {
            submitLock.unlock();
        }
    }

    /**
     * passivation 收尾。我在 {@code running} 已复位、许可已释放之后才尝试最终摘除，否则 canRecycle 不成立。
     * <p>
     * 复用统一的最终摘除入口 {@link ActorRuntime#tryRemoveMailbox}，其内部会复核
     * {@code canRecycle}（含"队列已空 + 未在运行 + 空闲/离线条件"），因此：
     * - 期间没有新消息 → 摘除成功，actor 状态随之释放；
     * - 期间又有新消息到达 → 摘除自然失败（取消销毁），actor 继续存活并正常消费新消息。
     * <p>
     * "新消息取消销毁"由两道保护共同保证（互补，不依赖单一机制）：
     * 1) 提交路径在 {@code offer} 中作废 {@code passivationApproved}（最早的时机）；
     * 2) 执行线程消费到新的业务消息时清除批准标记（覆盖"提交早于本方法执行"的竞态）；
     * 此外 {@code canRecycle} 的空闲/离线条件本身也会因新消息刷新活跃时间而失败。
     */
    void finalizePassivation() {
        passivationApproved = false;
        if (!owner.tryRemoveMailbox(this, System.currentTimeMillis())) {
            // 未能摘除时（新消息到达等）我清掉请求标记，让后续扫描可以再次发起 passivation。
            passivationRequested = false;
        }
    }

    /**
     * passivation 未获批准时，我进入指数退避重试：立刻重试会把失败的落库打成风暴。
     */
    private void onPassivationRetryLater() {
        passivationRequested = false;
        passivationFailures++;
        owner.onPassivationFailure();
        long backoffMillis = ActorRuntimeDefaults.passivationBackoffMillis(passivationFailures);
        passivationRetryAtMillis = System.currentTimeMillis() + backoffMillis;
        if (passivationFailures % ActorRuntimeDefaults.PASSIVATION_FAILURE_WARN_EVERY == 0) {
            ActorLog.defaultLog.warn(
                    "<ActorRuntime> actor passivation keeps failing, actorId={}, failures={}, nextRetryInMs={}",
                    actorId, passivationFailures, backoffMillis
            );
        }
    }

    /**
     * 判断当前邮箱是否可回收。我把它做成纯判定、不摘除：摘除要回外层在提交锁内做。
     * <p>
     * 时序：
     * <ol>
     *   <li>策略未启用回收 → 直接 false（连活跃判定都不做）；</li>
     *   <li>过滤"仍活跃"的邮箱（运行中、在 ready 队列、在溢出队列、队列非空）→ false；</li>
     *   <li>交给策略自己判（{@link ActorLifecyclePolicy#canRecycle}）。判定逻辑在策略里，
     *       本方法<b>不认识</b>任何具体策略 —— 所以"加一种策略"不需要改这里。</li>
     * </ol>
     */
    boolean canRecycle(long nowMillis) {
        if (!lifecyclePolicy.isRecycleEnabled()) {
            return false;
        }
        if (isBusy()) {
            return false;
        }
        boolean due = lifecyclePolicy.canRecycle(nowMillis, lastActiveMillis.get());
        if (due) {
            // 我把日志留在这里而不是策略里：策略是纯判定，不该依赖日志设施；
            // 而"哪个 actor 为什么被回收"是排查时唯一能直接看到的线索。
            ActorLog.defaultLog.debug(
                    "<ActorRuntime> recycle eligible, actorId={}, policy={}", actorId, lifecyclePolicy.name());
        }
        return due;
    }
    /**
     * 该邮箱是否已持有业务 actor 状态。我用它决定卸载时能不能直接摘。
     * <p>
     * 只在执行线程写入 {@code actor}，回收线程读取它决定是否走 passivation；
     * {@code null} 表示"尚无状态"（没处理过消息，或初始化失败），可直接摘除。
     */
    boolean hasActor() {
        return actor != null;
    }

    /**
     * 关服补投循环的判据：这个邮箱是否<b>还有尚未落库的状态</b>需要一次最终 passivation。
     * <p>
     * 与 {@link #shutdownPassivationSettled()} 的分工：那个是「这一轮要不要再问它」的廉价预判
     * （不拿锁）；本方法是「关服能不能收敛」的硬条件 —— 只要还有「未退休 + 持 actor + 状态未保存」的邮箱，
     * 关服就不能提前 {@code forceShutdown()}。少了这条判据，{@code shutdownGracefully} 会在
     * 「首轮投递时邮箱正忙、随即空闲」这类时序上直接跳过等待，把刚投进去的 passivation 连同状态一起丢掉。
     */
    boolean needsShutdownPassivation() {
        return !retired && hasActor() && !stateSavedByPassivation;
    }

    /**
     * 关闭收尾：在提交锁内置 {@code retired} 并排空残留消息，作为「已停止接收」的最后一道闸门。
     * <p>
     * 它和 {@link #offer} 的顺序共同构成无悬挂不变量：{@code forceShutdown()} 先置
     * {@code accepting=false}，再逐个调用本方法（持锁置 retired + 排空）；任何已越过外层
     * {@code closed()} 检查的提交，要么在本方法持锁前入队（必被这里 fail 掉），要么在本方法之后入队
     * （在 {@code offer} 里看到 {@code !acceptingMessages()} 直接失败）。两者都不会留下悬挂的 future。
     */
    void failAndRetireForClosedRuntime() {
        List<PendingItem> drained;
        submitLock.lock();
        try {
            retired = true;
            drained = queue.isEmpty() ? null : new ArrayList<>(queue);
            queue.clear();
            running.set(false);
            inReadyQueue.set(false);
            overflowQueued.set(false);
            if (modulePermit != null) {
                modulePermit.removeWaiter(this);
            }
            inModuleWaitQueue.set(false);
        } finally {
            submitLock.unlock();
        }
        // 出锁后再 fail：completeExceptionally 会同步触发调用方回调，不该在提交锁内跑用户代码。
        if (drained != null) {
            for (PendingItem pending : drained) {
                pending.fail(actorId, new IllegalStateException(ActorRuntimeDefaults.RUNTIME_CLOSED_MESSAGE));
            }
        }
    }

    /**
     * 摘除并返回业务 actor 实例。我同时清空字段，避免重复回调与延迟回收。
     * <p>
     * 加提交锁的原因：摘除路径不止一条（回收扫描、关服收敛、模块卸载），而
     * {@link java.util.concurrent.ConcurrentHashMap} 的遍历是弱一致的 —— 已被并发摘除的邮箱仍可能被遍历到，
     * 于是两个线程都会执行"读 actor → 置 null"，<b>同一个实例的 onDestroy 会被调用两次</b>（业务被迫幂等）。
     * 加锁后 detach 变成"恰好一次"。
     */
    ManagedActor detachActor() {
        submitLock.lock();
        try {
            ManagedActor current = actor;
            actor = null;
            return current;
        } finally {
            submitLock.unlock();
        }
    }

    /**
     * 是否已被摘除。我按"从索引移除并标记 retired"来判，两者缺一都不算。
     */
    boolean isRetired() {
        return retired;
    }

    /**
     * 刷新活跃时间。我只在策略要求维护时做，省掉提交热路径上的一次原子写。
     * <p>
     * 按策略短路：不读 {@code lastActiveMillis} 的策略（{@link ActorLifecyclePolicy#ALWAYS_ALIVE}）
     * 连这次原子写都省掉 —— 本方法在<b>每次提交</b>与<b>每条消息执行后</b>都会被调用，
     * 是提交/消费热路径上的一部分。
     */
    private void touch() {
        if (trackLastActiveMillis) {
            lastActiveMillis.set(System.currentTimeMillis());
        }
    }

    /**
     * 单次入队的结果。我要求把"邮箱已被回收"与"邮箱已满"分开：两者的处置完全不同。
     * <p>
     * 两者处理方式完全不同：前者要换新邮箱重试（回收竞态的正常路径），后者是真正的背压拒绝。
     * 本枚举只属于邮箱（调用方拿到的返回值语义由各 {@code submit*} 约定），因此作为嵌套类型放在这里。
     */
    enum OfferResult {
        /**
         * 入队成功。我让调用方可以继续等 future，不必自己判断是否已入队。
         */
        ACCEPTED,
        /**
         * 邮箱已被回收。我要求调用方换新邮箱重试，而不是当成功处理。
         */
        RETIRED,
        /**
         * runtime 已停止接收（关闭中或已关闭）。我要求调用方<b>直接快速失败</b>：
         * 这与 {@link #RETIRED} 的区别是「不需要换新邮箱重试」—— 整个 runtime 都在关，
         * 重试只会拿到同一个（或下一个同样关闭的）邮箱，白转几次后仍然失败。
         */
        CLOSED,
        /**
         * 邮箱已满。我要求调用方快速失败：这就是背压，不能改成无限等待。
         */
        FULL
    }

    /**
     * 关闭语义的异常（有返回值路径）。与 {@code ActorRuntime.closedException()} 保持同一类型与措辞，
     * 好让调用方不必区分「runtime 外层检查发现关闭」与「入队时发现关闭」这两种来源。
     */
    private static IllegalStateException closedException() {
        return new IllegalStateException(ActorRuntimeDefaults.RUNTIME_CLOSED_MESSAGE);
    }

    /**
     * 关闭语义的异常（无返回值路径）。{@link RejectedExecutionException} 是「这次调用没被受理」的可重试语义，
     * 与邮箱满一致；详见 {@code ActorRuntime.closedRejection()} 的类型取舍说明。
     */
    private static RejectedExecutionException closedRejection() {
        return new RejectedExecutionException(ActorRuntimeDefaults.RUNTIME_CLOSED_MESSAGE);
    }

    /**
     * 邮箱索引的摘除动作。我把它做成接口，由索引的持有者（运行时）实现。
     * <p>
     * 之所以要回调出去：索引在运行时手里，而"判定 + 摘除"必须与提交路径共用本类
     * {@link #submitLock}。让调用方把摘除动作传进来，既保住了原子性，也避免把锁和
     * {@code retired} 标记暴露成公开状态。
     */
    interface IndexRemoval {
        /**
         * 从索引中摘除该邮箱。我用 {@code remove(key, value)}：避免摘掉别人后来放进来的邮箱。
         *
         * @return true 表示确实摘除了（索引里就是它）
         */
        boolean removeFromIndex(ActorMailbox mailbox);
    }

    /**
     * 框架内部的 passivation 消息。我把它做成内部消息，好让它与业务消息共用串行上下文。
     * <p>
     * 属性固定为 {@link ActorShutdownDisposition#MUST_CONSUME}：
     * 不受业务"可丢弃"语义影响，关闭阶段也会尽量排空（给业务最后一次保留状态的机会）。
     * <p>
     * 声明为 mailbox 的非静态内部类，便于直接回写 passivation 状态标记。
     */
    private final class PendingPassivation implements PendingItem {
        @Override
        public ActorShutdownDisposition shutdownDisposition() {
            return ActorShutdownDisposition.MUST_CONSUME;
        }

        @Override
        public boolean requiresActor() {
            return true;
        }

        @Override
        public boolean refreshesActivity() {
            return false;
        }

        @Override
        public void run(String actorId, ManagedActor target) {
            PassivationOutcome outcome;
            try {
                PassivationOutcome declared = target.onPassivate();
                outcome = declared == null ? PassivationOutcome.RETRY_LATER : declared;
            } catch (Throwable t) {
                ActorLog.defaultLog.error("<ActorRuntime> actor onPassivate failure, actorId={}", actorId, t);
                outcome = PassivationOutcome.RETRY_LATER;
            }
            if (outcome == PassivationOutcome.DESTROY) {
                // 批准销毁后，真正的摘除我留到 runMailbox 收尾时做（那时 running 已复位，canRecycle 才成立）。
                passivationRequested = false;
                passivationFailures = 0;
                // 我在提交锁内复核「队列是否已空」：这次 onPassivate 保存的是「此刻之前」的状态，
                // 若期间又有业务消息入队（它们会修改内存状态），这次保存就没有覆盖它们 ——
                // 既不能批准销毁（否则新变更被一起摘掉），也不能标「已保存」（它们尚未落库）。
                // 返回值交给下一次 requestPassivation / requestShutdownPassivation 重新投递。
                // 必须持 submitLock：offer() 也在这把锁里清这两个标记，不持锁会出现
                // 「offer 先清、这里后置 true」的覆盖，把刚产生的新状态误标成已保存。
                submitLock.lock();
                try {
                    if (queue.isEmpty()) {
                        passivationApproved = true;
                        // 我置粘性标记「状态已落库」，供模块卸载判定「可以安全摘除」。
                        stateSavedByPassivation = true;
                    }
                } finally {
                    submitLock.unlock();
                }
                return;
            }
            onPassivationRetryLater();
        }

        @Override
        public void fail(String actorId, Throwable cause) {
            // 关闭/摘除导致 passivation 未执行时，我只清标记：actor 状态会随邮箱一起释放。
            ActorLog.defaultLog.warn(
                    "<ActorRuntime> passivation request not executed, actorId={}", actorId, cause);
            passivationRequested = false;
        }
    }

}