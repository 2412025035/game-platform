package com.zyd.game.windowbench;

import com.zyd.game.actor.ActorKey;
import com.zyd.game.actor.ActorLifecyclePolicy;
import com.zyd.game.actor.ModuleActorEntry;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 驱动模块入口：基准自己声明的 {@link ModuleActorEntry}，用于把模拟负载投进框架。
 * <p>
 * 为什么需要它：{@code ActorRuntime} / {@code ActorRuntimeSettings} / {@code ActorRuntimeFactory}
 * 都是<b>包内可见</b>的实现细节，外部模块拿不到。这不是限制而是设计 —— 业务只应该通过
 * {@link ModuleActorEntry} 入口提交，于是本基准也走<b>与业务完全相同的那条公开路径</b>：
 * 提交 → 模块登记 → 模块许可 → 邮箱 → dispatcher → 消息体。测出来的就是生产路径的能力。
 * <p>
 * 副作用（有意为之）：负载会经过真实的模块许可与邮箱容量两道闸门，
 * 所以 {@code moduleGate} 命令才能复现"窗口配很大但吞吐被模块额度固定"的现象。
 * <p>
 * 一个 JVM 内只创建一次（构造即登记，重复登记会 fail-fast），因此档位与模块额度在
 * 进程启动时固定 —— 这也是"一个窗口一个子进程"的另一个原因。
 */
public final class BenchDriverEntry extends ModuleActorEntry {

    /**
     * 驱动模块名（出现在 actorId 前缀与日志里，便于与业务模块区分）。
     */
    public static final String MODULE = "windowbench";
    /**
     * actor 类型段（一个 module 一种类型）。
     */
    public static final String ACTOR_TYPE = "load";

    private static volatile BenchDriverEntry instance;
    private static final ReentrantLock INIT_LOCK = new ReentrantLock();

    /**
     * 本进程的运行参数：邮箱容量等钩子需要读它。
     */
    private final BenchPlan plan;

    private BenchDriverEntry(BenchPlan plan) {
        // ModuleActorEntry 要求模块额度 >= 1（0 会被 fail-fast 拒绝，这是框架的有意设计：
        // 额度为 0 会让该模块所有消息永久阻塞）。这里传"按配置解析"哨兵：
        // 额度来自子进程临时 XML 里的 <Module name="windowbench" .../> 覆盖
        // （扫额度时逐值变化）或 Common 默认值 —— 也是"按模块分配资源"走的同一条路径。
        super(MODULE, plan.profile(), MODULE_PERMIT_FROM_CONFIG);
        this.plan = plan;
    }

    /**
     * 创建/复用本进程的驱动入口（重复调用返回同一个实例）。
     */
    public static BenchDriverEntry of(BenchPlan plan) {
        BenchDriverEntry current = instance;
        if (current != null) {
            return current;
        }
        INIT_LOCK.lock();
        try {
            if (instance == null) {
                instance = new BenchDriverEntry(plan);
            }
            return instance;
        } finally {
            INIT_LOCK.unlock();
        }
    }

    /**
     * 提交一条无返回值消息（模拟负载的常规路径）。
     */
    public static void submitBody(long actorId, Runnable body) {
        BenchDriverEntry entry = instance;
        if (entry == null) {
            throw new IllegalStateException("BenchDriverEntry 尚未初始化，请先调用 of(plan)");
        }
        entry.submitCritical(ActorKey.of(MODULE, ACTOR_TYPE, actorId), body);
    }

    /**
     * 提交一条有返回值消息，返回 future（需要"提交 → 完成"端到端时使用）。
     */
    public static <T> CompletableFuture<T> invokeBody(long actorId, Supplier<T> body) {
        BenchDriverEntry entry = instance;
        if (entry == null) {
            throw new IllegalStateException("BenchDriverEntry 尚未初始化，请先调用 of(plan)");
        }
        return entry.invokeCritical(ActorKey.of(MODULE, ACTOR_TYPE, actorId), body);
    }

    /**
     * 单 actor 邮箱容量：由 {@code --mailbox} 控制，用来观察背压从哪个水位开始。
     */
    @Override
    protected int mailboxCapacityOf(ActorKey actorKey) {
        return plan.mailboxCapacity();
    }

    /**
     * 生命周期固定 {@code ALWAYS_ALIVE}：基准不测回收，避免回收扫描与控制面线程争抢 CPU 污染吞吐。
     */
    @Override
    protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
        return ActorLifecyclePolicy.ALWAYS_ALIVE;
    }

    /**
     * 本进程使用的档位（压 Global 还是 Sworn；两者窗口互相独立）。
     */
    public BenchPlan plan() {
        return plan;
    }
}
