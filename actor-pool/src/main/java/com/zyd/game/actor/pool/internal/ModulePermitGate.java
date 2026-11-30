package com.zyd.game.actor.pool.internal;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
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
     * 生效额度。我要求它<b>逐字生效</b>、不被窗口收敛；它不可变，用于算 {@code inFlight}。
     */
    private final int maxConcurrentTasks;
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

    public ModulePermitGate(int maxConcurrentTasks) {
        this.maxConcurrentTasks = maxConcurrentTasks;
        this.semaphore = new Semaphore(maxConcurrentTasks);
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
        if (ActorObservation.ENABLED) {
            // 我只有拿到许可后才算 inUse：失败路径上 availablePermits()==0，拿它算会得出错的在管数。
            // 算出来的 inUse 恰好等于 max，会把峰值虚高到额度上限，让报告显示"额度一直占满"。
            int inUse = maxConcurrentTasks - semaphore.availablePermits();
            peakInFlight.accumulateAndGet(inUse, PEAK_MAX);
        }
        return true;
    }

    /**
     * 归还一个许可。我在执行收尾与提交失败时调用它，漏一次就漏一份额度。
     */
    public void release() {
        semaphore.release();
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