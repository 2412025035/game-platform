package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorPermitExpansionPolicy;
import java.util.ArrayDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntBinaryOperator;

/**
 * 模块级并发许可 + 该许可的<b>区间峰值</b>记录（包内可见，只给框架自己用）。
 * <p>
 * 存在的唯一理由：光有 {@code Semaphore} 答不出"这个模块到底需要多少并发"。
 * {@code Semaphore.availablePermits()} 是<b>瞬时值</b>，而调用它的
 * {@link ModulePermitReporter} 默认 60 秒才采一次 —— 一个耗时几十微秒的消息，
 * 落在采样点上的概率约等于 0。
 * <p>
 * <b>实测踩到过（2026-09-29）</b>：{@code sworn-write} 脚本让 5 个玩家建队/退队 37 轮、
 * 并真的创建出了 {@code UserSwornTeamActor}（userId 17000451~17000455），
 * 但同一分钟的 {@code <ActorModulePermit>} 上报仍是 {@code inFlight=0, usage=0%}。
 * 那次运行 09:45:57 开始、09:46:06 写入、tick 在 09:46:13 —— 写入与采样相差 7 秒。
 * 于是"有流量"与"有数据"之间差了一个必须修的东西：记录<b>区间内的最高水位</b>，
 * 而不是在 tick 那一刻去问"现在有几个在跑"。
 * <p>
 * 并发约定：{@link #tryAcquire()} 由 dispatcher 单线程调用，{@link #release()} 由执行线程调用，
 * 两者之间只通过 {@code Semaphore} 同步；峰值用 {@link AtomicInteger#accumulateAndGet} 更新，
 * 因此不需要额外锁。<b>峰值是近似值</b>：{@code tryAcquire} 成功到读取 {@code availablePermits()}
 * 之间若有其它线程 release，算出来的 {@code inUse} 会偏小 —— 对"估计需要多大额度"这个用途，
 * 偏小是可接受的（它只会让我们保守，不会让我们高估容量）。
 * <p>
 * <b>不变量</b>：{@code 0 <= peakInFlight() <= maxConcurrentTasks()}。
 * 由 {@code Semaphore} 的许可总数保证 —— 峰值只在 {@code tryAcquire()} 成功后按
 * {@code max - availablePermits()} 计算，而 {@code availablePermits()} 永远 {@code >= 0}。
 */
public final class ModulePermitGate {

    /**
     * 生效额度。我要求它<b>逐字生效</b>、不被窗口收敛；扩容后它会变大，所以不是 final。
     * <p>
     * 为什么是 {@code volatile} 而不是加锁读：它被 {@link #inFlight()} / {@link #recordPeakIfEnabled()}
     * 在热路径上读，而写只发生在扩容那一刻（周期上报线程，默认 60 秒一次）。
     * 允许读到"扩容前"的旧值：那只影响一次 {@code inFlight} 的算法基准，
     * 而 {@link #expandTo(int)} 先放许可再改字段，两者都改完之后才稳定。
     */
    private volatile int maxConcurrentTasks;
    /**
     * 自动扩容策略。默认 {@link ActorPermitExpansionPolicy#none()}（不扩容）。
     * <p>
     * 它由模块入口声明、随许可一起登记；本类只负责回答"下一步该到多少"
     * （{@link ActorPermitExpansionPolicy#nextPermit(int)}），
     * <b>预算校验不在这里做</b> —— 那是 {@code ModuleRegistry} 在登记锁内的事，
     * 因为"Σ额度 <= 窗口"必须与其它模块的登记互斥。
     */
    private final ActorPermitExpansionPolicy expansionPolicy;
    /**
     * 共享许可。我让同一模块的多个邮箱共用同一个实例，所以额度是模块级而不是邮箱级。
     */
    private final Semaphore semaphore;
    /**
     * 自上次 {@link #peakAndReset()} 以来的最高在管数。我用高水位回答"额度够不够"，而不是看瞬时值。
     * <p>
     * 用 {@code AtomicInteger} 而不是普通 int：{@code tryAcquire()} 在 dispatcher 线程，
     * {@code peakAndReset()} 在上报线程，两者必须无锁共存 —— 上报是观测路径，
     * 不能为了读一个计数去和热路径抢锁。
     */
    private final AtomicInteger peakInFlight = new AtomicInteger(0);
    /**
     * 峰值比较算子。我用 {@code accumulateAndGet} 一次原子操作更新峰值，不加锁。
     * <p>
     * 提成静态常量，而不是在 {@link #tryAcquire()} 里直接写 {@code Math::max}：
     * 非捕获方法引用虽然是复用的（metafactory 缓存），但把"每次 acquire 都不分配对象"
     * 变成<b>结构上成立</b>比"依赖运行时缓存"更可靠 —— 这是热路径，
     * 不该留下任何需要解释的分配。
     */
    private static final IntBinaryOperator PEAK_MAX = Math::max;

    /**
     * 模块等待队列的互斥锁。<b>只保护等待队列本身</b>（加/取/删），与 {@code Semaphore} 的
     * 许可计数无关。
     * <p>
     * 为什么需要它：原先"拿不到模块许可"时 dispatcher 只能 {@code parkNanos(1ms)} 后回队尾轮转，
     * 于是热点模块把自己的邮箱排在 ready 队列里，同 runtime 下别的模块会被一起拖慢
     * （每个被拒的邮箱都白睡 1ms）。改成"登记到模块自己的等待队列、由 release 唤醒"后，
     * 等待不占 ready 队列、也不占并发窗口。
     * <p>
     * <b>丢唤醒的防线</b>：入队与"再试一次拿许可"必须在同一把锁内完成（见
     * {@link #tryAcquireOrPark}），否则会出现"release 发生在 tryAcquire 失败之后、入队之前"——
     * 那次 release 看不到等待者就没人唤醒了。锁内二次 {@code tryAcquire} 保证：
     * 只要许可在入队之前被归还，这里一定能拿到；拿不到才入队，而之后的 release 必然看得到它。
     */
    private final ReentrantLock waitLock = new ReentrantLock();
    /**
     * 等这个模块许可的邮箱，一律队尾入、队头出（FIFO；此前的按级别插队会把慢路径饿死）。
     * <p>
     * 只在 {@link #waitLock} 下增删。用 {@code ArrayDeque} 而不是并发队列：所有访问都在锁内，
     * 队列本身不需要线程安全；而这里的临界区只在"模块打满"的慢路径上，锁竞争不是瓶颈。
     */
    private final ArrayDeque<ActorMailbox> waiters = new ArrayDeque<>();
    /**
     * 等待者数量的无锁简读副本。我用它把 {@link #hasSparePermit()} 与 release 的"有没有人要唤醒"
     * 变成一次 volatile 读，避免在 {@code canSelfContinueNow} 这类高频只读判定里抢 {@link #waitLock}。
     * <p>
     * 它<b>只用于判定，不用于队列操作</b>：真正的增删仍以 {@link #waiters}（在锁内）为准。
     * 允许它短暂偏大（多判一次"没有富余"→ 让出，无害），不允许偏小（那会让等待者被忽略）。
     */
    private final AtomicInteger waiterCount = new AtomicInteger();

    public ModulePermitGate(int maxConcurrentTasks) {
        this(maxConcurrentTasks, ActorPermitExpansionPolicy.none());
    }

    /**
     * @param maxConcurrentTasks 初始额度（{@code >= 1}）
     * @param expansionPolicy    自动扩容策略；{@code null} 视为 {@link ActorPermitExpansionPolicy#none()}
     */
    public ModulePermitGate(int maxConcurrentTasks, ActorPermitExpansionPolicy expansionPolicy) {
        this.maxConcurrentTasks = maxConcurrentTasks;
        this.semaphore = new Semaphore(maxConcurrentTasks);
        this.expansionPolicy = expansionPolicy == null ? ActorPermitExpansionPolicy.none() : expansionPolicy;
    }

    /**
     * 本模块声明的扩容策略（只读）。
     */
    public ActorPermitExpansionPolicy expansionPolicy() {
        return expansionPolicy;
    }

    /**
     * 把额度抬到 {@code newPermit}。只能增不能减，且必须由调用方保证预算（见 {@code ModuleRegistry}）。
     * <p>
     * 顺序是"先放许可、再改字段"：反过来的话，中间这一瞬 {@code inFlight() = 新额度 - 旧可用}
     * 会读出一个偏大的在管数，而这种偏大恰好会被当成"额度一直占满"。
     * 反过来（先放许可）只会短暂读出偏小的在管数，对"该不该扩容"的判断是保守方向。
     *
     * @return 真的扩了返回 {@code true}；{@code newPermit <= 当前值} 时返回 {@code false}（幂等）
     */
    boolean expandTo(int newPermit) {
        int current = maxConcurrentTasks;
        if (newPermit <= current) {
            return false;
        }
        semaphore.release(newPermit - current);
        this.maxConcurrentTasks = newPermit;
        return true;
    }

    /**
     * 非阻塞获取一个许可，成功时更新峰值。我要求非阻塞：拿不到就让位，不在 dispatcher 线程上等。
     *
     * @return true 表示已持有；false 表示额度已被同模块的其它邮箱占满（调用方应回队尾轮转）
     */
    public boolean tryAcquire() {
        if (!semaphore.tryAcquire()) {
            return false;
        }
        recordPeakIfEnabled();
        return true;
    }

    /**
     * 归还一个许可。我在执行收尾与提交失败时调用它，漏一次就漏一份额度。
     */
    public void release() {
        semaphore.release();
    }

    /**
     * 归还一个许可，并在有等待者时弹出一个交给调用方唤醒。
     * <p>
     * 与 {@link #release()} 的区别：它把"归还"和"唤醒一个等待邮箱"合成一步，
     * 用于 {@code ActorMailbox#releaseModulePermit}。先 {@code release()} 再查等待者：
     * 若 release 与入队并发，入队侧的锁内二次 {@code tryAcquire} 能自己拿到这个许可；
     * 若入队已完成，这里的 lock/poll 一定看得到它。
     *
     * @return 需要被重新调度的邮箱；没有等待者时返回 {@code null}
     */
    ActorMailbox releaseAndPollWaiter() {
        semaphore.release();
        if (waiterCount.get() == 0) {
            return null;
        }
        waitLock.lock();
        try {
            ActorMailbox next = waiters.pollFirst();
            if (next != null) {
                waiterCount.decrementAndGet();
            }
            return next;
        } finally {
            waitLock.unlock();
        }
    }

    /**
     * 尝试获取许可；拿不到就登记到模块等待队列。
     * <p>
     * <b>必须与"拿到许可"在同一把锁内判定</b>：见 {@link #waitLock} 的丢唤醒说明。
     *
     * @return true 表示已持有许可（未入队）；false 表示已登记进等待队列
     */
    boolean tryAcquireOrPark(ActorMailbox mailbox) {
        if (semaphore.tryAcquire()) {
            recordPeakIfEnabled();
            return true;
        }
        waitLock.lock();
        try {
            // 二次检查：release 可能刚发生在第一次 tryAcquire 失败之后。
            if (semaphore.tryAcquire()) {
                recordPeakIfEnabled();
                return true;
            }
            // FIFO：跨 actor / 同模块等待都按到达顺序，不做"关键消息插队头"。
            // 旧的 CRITICAL 插队会让默认(全 CRITICAL)流量把 ready 队列变成 LIFO，反而制造饥饿。
            waiters.addLast(mailbox);
            waiterCount.incrementAndGet();
            return false;
        } finally {
            waitLock.unlock();
        }
    }

    /**
     * 把一个邮箱从等待队列移除（关闭/摘除时用）。不在队列里时无副作用。
     */
    void removeWaiter(ActorMailbox mailbox) {
        if (waiterCount.get() == 0) {
            return;
        }
        waitLock.lock();
        try {
            if (waiters.remove(mailbox)) {
                waiterCount.decrementAndGet();
            }
        } finally {
            waitLock.unlock();
        }
    }

    /**
     * 本模块当前是否还有富余许可、且没有等待者。
     * <p>
     * 给 {@code ActorRuntime.canSelfContinueNow} 做只读判定：有等待者时让热点 actor 让出，
     * 否则同模块的其它邮箱永远排不上（自续跑会一直占着刚刚释放的名额）。
     */
    boolean hasSparePermit() {
        return waiterCount.get() == 0 && semaphore.availablePermits() > 0;
    }

    /**
     * 当前是否有邮箱在该模块的等待队列里（只读，供用例确定"模块额度确实被打满"后再放行前一条）。
     */
    boolean hasWaiters() {
        return waiterCount.get() > 0;
    }

    private void recordPeakIfEnabled() {
        if (ActorObservation.ENABLED) {
            // 我只有拿到许可后才算 inUse：失败路径上 availablePermits()==0，拿它算会得出错的在管数。
            // 算出来的 inUse 恰好等于 max，会把峰值虚高到额度上限，让报告显示"额度一直占满"。
            int inUse = maxConcurrentTasks - semaphore.availablePermits();
            peakInFlight.accumulateAndGet(inUse, PEAK_MAX);
        }
    }

    /**
     * 当前在管数（瞬时值）。我明确它只供日志与测试：用它判额度够不够会被采样骗到。
     */
    public int inFlight() {
        return maxConcurrentTasks - semaphore.availablePermits();
    }

    /**
     * 自上次重置以来的最高在管数。
     * <p>
     * <b>观测关闭时它恒为 0</b>（我 2026-10-20 补用例时确认）：{@link #tryAcquire()} 里那次
     * 原子写被 {@code ActorObservation.ENABLED} 包着，观测没开就不做 —— 所以读 0 只说明
     * "没在采集"，<b>不说明"这个模块没忙过"</b>。引用它做额度调参之前先确认
     * {@code -Dcom.zyd.game.actor.pool.observe=true} 是开着的。
     */
    public int peakInFlight() {
        return peakInFlight.get();
    }

    /**
     * 读取并清零峰值，返回清零前的值。我要求"读后清零"，否则下一次上报会把两个区间的峰值混起来。
     * <p>
     * 必须是"读 + 清"的<b>单一原子操作</b>（{@code getAndSet}）而不是"先 get 再 set"：
     * 后者会丢掉两次调用之间新增的峰值，表现为"某个周期明明很忙却报 0"——
     * 而"报 0"正好会被读的人解释成"这个模块不需要额度"，是最危险的误读方向。
     *
     * @return 本区间的最高在管数
     */
    public int peakAndReset() {
        return peakInFlight.getAndSet(0);
    }

    /**
     * 生效额度。我按配置值原样返回，不做二次收敛。
     */
    public int maxConcurrentTasks() {
        return maxConcurrentTasks;
    }
}