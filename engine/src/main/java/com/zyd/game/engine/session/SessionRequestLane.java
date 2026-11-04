package com.zyd.game.engine.session;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.api.log.LogContext;

import com.zyd.game.actor.ActorKey;
import com.zyd.game.actor.ActorLifecyclePolicy;
import com.zyd.game.actor.ActorLifecyclePreset;
import com.zyd.game.actor.ModuleActorEntry;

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
 * 因此不继承 {@code StatefulModuleActorEntry}、不覆写 {@code actorFactoryOf}
 * （默认返回 null）—— 回收路径零 passivation 开销。
 * <p>
 * <b>并发额度</b>：由 {@code actor/actor_runtime.xml} 解析
 * （{@code Module name="ms_session"} 覆盖 → {@code Common.moduleMaxConcurrentTasks} 默认值），
 * 不在代码里写死数字。改额度只需改 XML，不用重新编译。
 * 额度是"模块级并发许可"，上限是所属档位窗口，且同一档位 {@code Σ(模块额度) <= 窗口}
 * （违反时登记期直接抛异常，不会静默降级）。
 * <p>
 * <b>并发约定</b>：{@link #submitCritical} / {@link #submitNonCritical} 只入队并请求调度，立即返回；
 * 任务体在目标 actor 自己的串行上下文里执行。同一 sessionIdKey 的任务严格 FIFO，不同 key 之间并行。
 * <p>
 * <b>失败语义（与旧实现的关键差异）</b>：邮箱满时提交会被拒绝并计入
 * {@code ActorRuntimeStats.rejectedSubmissions}（可从 {@code ActorRuntimeMonitor.snapshot()} 读到）。
 * 旧 {@code MultiWorkers} 在队列满时只打一行 warn 就丢弃任务，线上查不到丢了多少；
 * 现在背压是可见的，但<b>调用方仍需自行决定被拒绝时怎么收尾</b>
 * （例如回一个错误码），否则请求会既不处理也不回包，客户端只能等超时。
 */
public final class SessionRequestLane extends ModuleActorEntry {

    /**
     * 本通道的模块名（actorId 的第一段）。
     */
    public static final String MODULE = "ms_session";
    /**
     * 本通道的 type 段。module 已经唯一决定入口类与 actor 类型，type 不参与分派，
     * 只用于自检与日志定位。
     */
    public static final String TYPE_SESSION = "session";

    /**
     * 进程内单例。必须是具名类（不能写成匿名类/lambda）：
     * 框架按 {@code getClass()} 校验"一个 module 只能有一个入口类"。
     */
    private static final SessionRequestLane INSTANCE = new SessionRequestLane();

    private SessionRequestLane() {
        super(MODULE, MODULE_PERMIT_FROM_CONFIG);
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
    public static void submitCritical(int sessionIdKey, Runnable task) {
        // 跨线程边界（本类是全引擎唯一一条"引擎 → actor"的通道）：
        // 在提交方捕获关联字段，任务在 actor 的虚拟线程上执行时恢复 —— 虚拟线程不继承 ThreadLocal
        INSTANCE.submitCritical(keyOf(sessionIdKey), LogContext.wrap(task));
    }

    /**
     * 提交非关键任务：可重算、关闭时允许丢弃。
     * <p>
     * 用于会话事件通知（关闭 / 空闲等）：关服时丢弃它们不会丢状态。
     *
     * @param sessionIdKey 会话 id
     * @param task         任务体
     */
    public static void submitNonCritical(int sessionIdKey, Runnable task) {
        // 同 submitCritical：会话事件（关闭/空闲）也在 actor 线程上执行，字段必须一起带过去
        INSTANCE.submitNonCritical(keyOf(sessionIdKey), LogContext.wrap(task));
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
