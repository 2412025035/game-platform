package com.zyd.game.engine.session;
import com.zyd.game.actor.ActorLane;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.api.log.LogContext;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.zyd.game.actor.ActorKey;
import com.zyd.game.actor.ActorLifecyclePolicy;
import com.zyd.game.actor.ActorLifecyclePreset;
import com.zyd.game.actor.ActorTypeEntry;

/**
 * 会话请求通道：按 {@code sessionIdKey} 把请求串行化到同一个 actor 邮箱。
 * <p>
 * <b>定位</b>：替代原 {@code com.zyd.game.engine.threadpool.MultiWorkers}。
 * 旧实现按 {@code sessionIdKey % WorkerNum} 把任务分片到固定的 Worker 线程，
 * 保证同一会话串行；本类用 {@code ActorKey(module, type, id)} 表达同一件事 ——
 * 同一个 actorId 只有一个邮箱，框架保证其消息串行执行。
 * <p>
 * <b>为什么是无状态入口</b>：分片在这里只提供"串行上下文"，没有需要持久化的 per-session 状态
 * （会话状态在 {@code SessionImpl} 里，属于传输层，与 actor 无关）。
 * 因此不继承 {@code StatefulActorTypeEntry}、不覆写 {@code actorFactoryOf}
 * （默认返回 null）—— 回收路径零 passivation 开销。
 * <p>
 * <b>并发额度</b>：由 {@code actor/actor_runtime.xml} 解析
 * （{@code Module name="ms_session"} 覆盖 → {@code Common.moduleMaxConcurrentTasks} 默认值），
 * 不在代码里写死数字。改额度只需改 XML，不用重新编译。
 * 额度是"模块级并发许可"，上限是所属档位窗口，且同一档位 {@code Σ(模块额度) <= 窗口}
 * （违反时登记期直接抛异常，不会静默降级）。
 * <p>
 * <b>并发约定</b>：{@link #submit} / {@link #submitDroppable} 只入队并请求调度，立即返回；
 * 任务体在目标 actor 自己的串行上下文里执行。同一 sessionIdKey 的任务严格 FIFO，不同 key 之间并行。
 * <p>
 * <b>失败语义（与旧实现的关键差异）</b>：邮箱满时提交会被拒绝并计入
 * {@code ActorRuntimeStats.rejectedSubmissions}（可从 {@code ActorRuntimeMonitor.snapshot()} 读到），
 * 本类另外把它累计到 {@link #rejectedSubmissions()}。
 * 旧 {@code MultiWorkers} 在队列满时只打一行 warn 就丢弃任务，线上查不到丢了多少。
 * <p>
 * <b>背压怎么闭环（P1-3，2026-12-07）</b>：{@link #submit} 仍然在拒绝时抛
 * {@code RejectedExecutionException}（老调用方不受影响）；新路径用
 * {@link #trySubmit(int, Runnable)} —— 返回 {@code false} 而不是抛，
 * 由 {@code MessageAsynHandler} 释放入站缓冲并回调 {@code onRequestRejected}
 * （默认记 WARN，业务可覆写回错误码）。<b>不闭环的后果</b>是请求既不处理也不回包，
 * 客户端只能等超时，而服务端日志里没有任何线索。
 */
public final class SessionRequestLane extends ActorTypeEntry {

    /**
     * 本通道的 actorType（actorId 的第一段）。决定入口类、lane 与生命周期。
     */
    public static final String MODULE = "session";
    /**
     * 本通道的 variant 段。actorType 已唯一决定入口类与 actor 类型，
     * variant 不参与分派，只用于自检与日志定位。
     */
    public static final String TYPE_SESSION = "request";

    /**
     * 进程内单例。必须是具名类（不能写成匿名类/lambda）：
     * 框架按 {@code getClass()} 校验"一个 module 只能有一个入口类"。
     */
    private static final SessionRequestLane INSTANCE = new SessionRequestLane();

    /**
     * 被拒绝的关键提交累计数（邮箱满 / runtime 已关闭）。
     * <p>
     * 它是"背压是否生效"的唯一精确读数：只在失败分支 +1，不采样、不猜。
     * 读它的人按 {@code > 0} 决定「加大 ms_session 额度」还是「查下游」。
     */
    private static final java.util.concurrent.atomic.AtomicLong REJECTED_SUBMISSIONS =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * "已入队但还没执行完"的关键任务数（P2-2，2026-12-07）。
     * <p>
     * <b>它是优雅停服的排空判据</b>：停服时先停监听、再等它降到 0（有上限），最后才回滚命令链。
     * 只在<b>提交成功之后</b> +1、在任务体 {@code finally} 里 -1 —— 放在"提交前 +1"会让被拒的
     * 提交也占一个位置，排空永远等不到 0。
     */
    private static final AtomicLong IN_FLIGHT_TASKS = new AtomicLong();

    private SessionRequestLane() {
        super(MODULE, ActorLane.NORMAL);
    }

    /**
     * 显式登记本模块（幂等）。由 {@code GameServerEngine} 启动路径调用。
     * <p>
     * 不调用也能工作（首次提交会触发本类静态初始化完成登记），但那样"档位、模块额度、邮箱参数"
     * 就取决于隐式的首次访问时机；显式调用把登记变成确定的一步，也让"额度解析结果"在启动日志里可见。
     */
    public static void bootstrap() {
        INSTANCE.ensureRegistered();
    }

    /**
     * 提交关键任务：有副作用、关闭时必须消费完。
     * <p>
     * 用于消息处理链路：丢掉一条已解析的请求等于丢掉一次业务操作，且调用方不会收到任何回包。
     *
     * @param sessionIdKey 会话 id（{@code SessionIdentifier.getSessionIdKey()}）
     * @param task         任务体；只允许在串行上下文里执行，不要阻塞等待其它 actor 的结果
     */
    public static void submit(int sessionIdKey, Runnable task) {
        // 跨线程边界（本类是全引擎唯一一条"引擎 → actor"的通道）：
        // 在提交方捕获关联字段，任务在 actor 的虚拟线程上执行时恢复 —— 虚拟线程不继承 ThreadLocal
        Runnable counted = counted(task);
        try {
            INSTANCE.submit(keyOf(sessionIdKey), LogContext.wrap(counted));
        } catch (RuntimeException e) {
            // 没入队：把 counted() 刚加的计数还回去，否则排空会一直等一个不存在的任务。
            IN_FLIGHT_TASKS.decrementAndGet();
            throw e;
        }
    }

    /**
     * 提交非关键任务：可重算、关闭时允许丢弃。
     * <p>
     * 用于会话事件通知（关闭 / 空闲等）：关服时丢弃它们不会丢状态。
     *
     * @param sessionIdKey 会话 id
     * @param task         任务体
     */
    public static void submitDroppable(int sessionIdKey, Runnable task) {
        // 同 submit：会话事件（关闭/空闲）也在 actor 线程上执行，字段必须一起带过去
        INSTANCE.submitDroppable(keyOf(sessionIdKey), LogContext.wrap(task));
    }

    /**
     * 提交关键任务，并<b>告诉调用方是否真的入队</b>（P1-3，2026-12-07）。
     * <p>
     * 邮箱满 / runtime 已关闭时返回 {@code false}（而不是把 {@code RejectedExecutionException}
     * 往上抛）：调用方在 IO 线程上，异常会被 {@code exceptionCaught} 当成读错误关掉一条合法连接，
     * 而真正的原因是"服务器现在忙"。拒绝计数见 {@link #rejectedSubmissions()}。
     *
     * @param sessionIdKey 会话 id
     * @param task         任务体
     * @return {@code true} = 已入队；{@code false} = 被拒（任务不会执行）
     */
    public static boolean trySubmit(int sessionIdKey, Runnable task) {
        Runnable counted = counted(task);
        try {
            INSTANCE.submit(keyOf(sessionIdKey), LogContext.wrap(counted));
            return true;
        } catch (java.util.concurrent.RejectedExecutionException e) {
            IN_FLIGHT_TASKS.decrementAndGet();
            REJECTED_SUBMISSIONS.incrementAndGet();
            return false;
        } catch (RuntimeException e) {
            IN_FLIGHT_TASKS.decrementAndGet();
            throw e;
        }
    }

    /**
     * 把任务包成"执行期间计入在途"的版本。
     * <p>
     * 计数在<b>包装时</b> +1（调用方紧接着就提交）：这样"提交成功到任务开始执行"之间也计得进去，
     * 排空不会在任务还排在邮箱里的时候就误判为 0。提交失败由调用方扣回。
     */
    private static Runnable counted(Runnable task) {
        IN_FLIGHT_TASKS.incrementAndGet();
        return () -> {
            try {
                task.run();
            } finally {
                IN_FLIGHT_TASKS.decrementAndGet();
            }
        };
    }

    /**
     * 当前在途关键任务数（诊断读数和排空判据）。
     *
     * @return 已入队但未执行完的任务数
     */
    public static long inFlightTaskCount() {
        return IN_FLIGHT_TASKS.get();
    }

    /**
     * 等待在途关键任务排空，最多 {@code timeoutMS} 毫秒（P2-2）。
     * <p>
     * <b>为什么是轮询而不是条件变量</b>：计数由 actor 的虚拟线程在任务结束时递减，
     * 而这里跑在关闭线程上；轮询（5ms）实现简单、不会漏掉唤醒，代价是停服期间多几次睡眠。
     * 停服是一次性事件，这点开销无所谓。
     * <p>
     * <b>返回 false 不是错误</b>：说明宽限期内没排空（下游慢或有长任务），
     * 调用方应记 WARN 后继续强制关闭 —— 卡住不停比丢几条请求更糟。
     *
     * @param timeoutMS 宽限期（毫秒），{@code <= 0} 表示不等待
     * @return {@code true} = 已排空；{@code false} = 超时（或等待被中断）
     */
    public static boolean awaitDrained(long timeoutMS) {
        if (IN_FLIGHT_TASKS.get() == 0) {
            return true;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMS));
        long pollNanos = TimeUnit.MILLISECONDS.toNanos(5);
        while (IN_FLIGHT_TASKS.get() > 0) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            try {
                TimeUnit.NANOSECONDS.sleep(Math.min(pollNanos, remaining));
            } catch (InterruptedException e) {
                // 恢复中断标志：关闭线程被中断时应尽快放弃等待（上层会继续强制关闭）。
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /**
     * 被拒绝的关键提交累计数（诊断读数）。
     * <p>
     * <b>给谁用</b>：排查「吞吐被钉死」时先看它 —— {@code > 0} 说明请求被邮箱背压挡回来了，
     * 应当加大 {@code actor/actor_runtime.xml} 里 {@code ms_session} 的额度；它同时也是
     * 判断"客户端超时到底是因为服务端忙还是网络坏"的一个精确信号。
     */
    public static long rejectedSubmissions() {
        return REJECTED_SUBMISSIONS.get();
    }

    /**
     * 本通道的邮箱生命周期：空闲 30 分钟即回收。
     * <p>
     * 必须覆写而不能沿用档位默认（{@code ALWAYS_ALIVE}）：本通道是<b>无状态</b>的，
     * 回收零代价；而不回收意味着"每个历史上发过消息的会话永久留一个邮箱"
     * （框架实测约 1KB/actor），内存随会话数单调增长且不会回落。
     * <p>
     * 选择 30 分钟而不是 5 分钟：正常在线会话的消息间隔远小于 30 分钟，
     * 回收只发生在会话真正结束之后；即使判早了，重建的也是一个空邮箱，
     * 无状态通道不会因此丢任何东西。有效回收延迟约等于 30 分钟 + 扫描周期（兜底 30 秒）。
     */
    @Override
    protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
        return ActorLifecyclePreset.IDLE_30_MIN;
    }

    private static ActorKey keyOf(int sessionIdKey) {
        return ActorKey.of(MODULE, TYPE_SESSION, sessionIdKey);
    }
}
