package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ActorManager;
import com.zyd.game.actor.pool.internal.TypePermitGate;
import com.zyd.game.actor.pool.internal.TypePermitReporter;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * 模块级 actor 入口模板。我把它做成业务侧的首选入口：一个 module 一个入口类，业务只调静态方法。
 * <p>
 * 一个子类代表一个模块门面，构造时完成两件事：
 * 1) 向 {@link ActorManager} 登记“module -> runtime 档位 + mailbox 参数解析器”；
 * 2) 取该 module 的共享并发许可（额度逐字生效；同一档位 {@code Σ(额度) <= 窗口} 由预算校验保证）。
 * <p>
 * 提交语义（与 {@link ActorManager} 一致）：提交方法<b>只负责入队并请求调度</b>，立即返回，
 * 消息体由目标 actor 在自己的串行上下文里执行。
 * <p>
 * <b>失败形态（调用点必须区分 —— 两条路径的处理方式完全不同）</b>：
 * <ul>
 *   <li>{@code submit*}（无返回值）：邮箱满、runtime 已关闭、或邮箱持续被回收时<b>同步抛</b>
 *       {@link java.util.concurrent.RejectedExecutionException}，调用点必须当场决定重试 / 降级 / 丢弃；
 *       消息体自身抛出的异常只记 ERROR 日志（没有 future 可兑现，业务拿不到）；</li>
 *   <li>{@code invoke*}（有返回值）：同样三种情况返回<b>已失败的 future</b>
 *       （{@code get()} 抛 {@link java.util.concurrent.ExecutionException}），
 *       消息体异常也会兑现到 future —— 所以有返回值的调用不必 try/catch，用 {@code whenComplete} 处理即可。</li>
 * </ul>
 * 两种形态不一致是有意的：无返回值路径没有 future，静默丢弃会让背压变成看不见的事故。
 * <p>
 * <b>可选加强</b>：{@code submit} / {@code submitActor} 各有一个带 {@link ActorSubmitRetry} 的重载，
 * 邮箱满时按"次数 + 退避"有界重试（默认 {@link ActorSubmitRetry#NONE} 不重试）。
 * 重试在<b>调用方线程</b>上等，只在"一条都不能少、晚几十毫秒无所谓"的写路径用；
 * 耗尽后抛的异常与不重试时逐字相同，{@code catch} 分支不用改。
 * <p>
 * 使用禁忌：
 * - <b>不要在消息体里阻塞等待其它 actor 的 {@code invoke*} 结果</b>
 * （例如 {@code invoke(...).get()}）：这会占用并发窗口，并可能在互相等待时互相饿死；
 * 需要二次投递时请用 {@code thenAccept}/{@code thenRun} 之类的异步回调继续提交；
 * - 不要在消息体里执行长耗时阻塞操作（会长期占用窗口与 carrier），必要时拆成多条消息。
 */
public abstract class ActorTypeEntry {

    /**
     * 本入口登记的 actor 类型名。actorId 的第一段就是它：路由、lane、cap 都按它落组。
     */
    private final String actorType;
    /**
     * 本入口声明的 lane。决定这个类型跟谁共享窗口，以及消息的默认关闭语义。
     * <p>
     * lane 只能由代码声明，配置不能改：它决定「可丢 / 不可丢」语义。
     */
    private final ActorLane lane;
    /**
     * 类型级并发许可。只有显式声明 cap 时才非 null；为 null 表示共享 lane 窗口。
     */
    private final TypePermitGate typePermit;

    /**
     * 不声明类型 cap：并发由 lane 提供。这是绝大多数类型的写法。
     *
     * @param actorType actor 类型名（actorId 第一段）
     * @param lane      执行资源池
     */
    protected ActorTypeEntry(String actorType, ActorLane lane) {
        this(actorType, lane, 0);
    }

    /**
     * 声明类型 cap：只给实测热点用。cap 是「该类型在该 lane 内同时执行的消息数上限」。
     * <p>
     * <b>cap 不是必需的</b>：不传 cap 就走 lane 共享窗口，新增类型零配置。
     * cap 的预算约束是 {@code Σ(该 lane 有 cap 的类型) <= lane 窗口}，在登记期校验。
     *
     * @param cap 类型并发上限，必须 &gt;= 1
     */
    protected ActorTypeEntry(String actorType, ActorLane lane, int cap) {
        this(actorType, lane, null, cap);
    }

    /**
     * 有状态入口的对应重载：不声明 cap。
     */
    protected ActorTypeEntry(String actorType, ActorLane lane, Class<?> actorTypeClass) {
        this(actorType, lane, actorTypeClass, 0);
    }

    /**
     * 有状态入口的对应重载：声明 cap。
     *
     * @param actorTypeClass 有状态入口的业务 actor 类型（无状态传 {@code null}）
     * @param cap            类型并发上限；&lt;= 0 表示不声明（共享 lane 窗口）
     */
    @SuppressWarnings("this-escape")
    protected ActorTypeEntry(String actorType, ActorLane lane, Class<?> actorTypeClass, int cap) {
        this.actorType = actorType;
        this.lane = lane == null ? ActorLane.NORMAL : lane;
        // 先登记类型所属 lane：cap 的预算校验（Σcap <= 窗口）要按该 lane 的窗口算。
        // 传方法引用而不是取值：构造器里子类字段还没初始化，此刻取值只会拿到「未初始化」的答案。
        ActorManager.INSTANCE.registerType(
                actorType, this.lane, this::resolveMailboxConfig, this::scopeOf, getClass());
        CapResolution resolution = resolveCap(actorType, cap, ActorRuntimeConfig.getInstance());
        if (cap > 0) {
            int configuredCap = ActorRuntimeConfig.getInstance().typeCap(actorType).orElse(cap);
            if (configuredCap != cap) {
                ActorLog.defaultLog.warn(
                        "<ActorTypeEntry> code type cap takes precedence over config, actorType={}, "
                                + "codeCap={}, configuredCap={}",
                        actorType, cap, configuredCap);
            }
        }
        if (resolution.cap() > 0) {
            this.typePermit = ActorManager.INSTANCE.typePermit(
                    actorType, resolution.cap(), resolution.source(), this::modulePermitExpansionPolicy);
            ActorLog.defaultLog.info(
                    "<ActorTypeEntry> type cap ready, actorType={}, lane={}, cap={}, source={}",
                    actorType, this.lane, typePermit.cap(), resolution.source());
        } else {
            // 代码与配置都未声明 cap：共享 lane 窗口，提交路径零额外开销。
            this.typePermit = null;
        }
        // 启动「按类型额度使用情况」的周期上报：它幂等，只需启动一次。
        // 放这里而不是让各服务端自己起：类型登记是所有服务端都会走的路（主服、跨服、压测端）。
        TypePermitReporter.startIfNeeded();
    }

    /**
     * 代码显式 cap 优先；代码未声明时读取 {@code <Type cap>}；两者都没有则共享 lane。
     * 抽成纯函数是为了用解析后的独立配置对象验证优先级，不污染全局配置单例。
     */
    static CapResolution resolveCap(String actorType, int codeCap, ActorRuntimeConfig config) {
        if (codeCap > 0) {
            return new CapResolution(codeCap, "code(<constructor>)");
        }
        int configured = config.typeCap(actorType).orElse(0);
        return configured > 0
                ? new CapResolution(configured, "config(<Type>)")
                : new CapResolution(0, "lane");
    }

    /**
     * 本类型 actor 的归属域。返回 {@code null} 表示不参与归属域批量关闭（默认）。
     * <p>
     * <b>只在 actor 创建时调用一次</b>，结果不可变（之后不再查询，避免业务状态变化导致
     * 索引与声明不一致）。实现必须是非阻塞的纯查询 —— 它在邮箱创建路径上同步执行，
     * 查库 / RPC 会拖住创建。
     * <p>
     * {@code kind=unit} 的 {@code id} 就是 {@code ZoneUnitId}（原 {@code ZoneUnitId}）。
     *
     * @param actorKey 目标 actor 的 key
     * @return 归属域；不参与时返回 {@code null}
     */
    protected ActorScope scopeOf(ActorKey actorKey) {
        return null;
    }

    /**
     * 显式（重复）登记本类型。幂等：重复登记不报错，也不换掉已有绑定。
     * <p>
     * 构造时已经登记过一次，本方法供<b>启动路径</b>显式调用，把登记时机从「谁先碰到入口类」
     * 变成确定的启动步骤；同一入口类重复登记是允许的，被其它入口类占用则直接失败。
     */
    public final void ensureRegistered() {
        ActorManager.INSTANCE.registerType(
                actorType, lane, this::resolveMailboxConfig, this::scopeOf, getClass());
    }

    /**
     * 卸载本模块。我要求两件事一起做：注销绑定（新提交立刻失败）+ 摘除存量邮箱（含一次 passivation）。
     * <p>
     * 用途：玩法下线 / 模块重建。<b>代价必须明确</b>：卸载会丢弃该模块所有未被 passivation 持久化的
     * actor 状态；passivation 失败（落库失败）的邮箱不会被摘除（保留 + 告警），但因为绑定已注销，
     * 之后无法再通过本入口访问它。只想"清缓存"请改用生命周期策略（空闲回收），不要用卸载。
     *
     * @return 被摘除的邮箱数量
     * @throws IllegalStateException 本模块未登记，或已被别的入口类接管
     */
    public final int shutdownType() {
        return ActorManager.INSTANCE.unregisterType(actorType, getClass());
    }

    /**
     * mailbox 参数解析器。我让 runtime 只在某 actor 首次创建邮箱时调用一次，之后不再问。
     * <p>
     * <b>包内可见（而不是 private）</b>：它就是本模块提供给 {@code ActorManager} 的
     * {@link ActorMailboxConfigResolver}（见构造器里的 {@code this::resolveMailboxConfig}），
     * 而"用例要把<b>真实入口解析链</b>接到一个短扫描周期的 runtime 上做端到端断言"时
     * 需要引用它 —— 否则只能去断言解析结果，测不到"维度声明 → 策略 → 真的被摘除"这条链。
     */
    ActorMailboxConfig resolveMailboxConfig(String actorId) {
        ActorKey actorKey = ActorKey.decode(actorId);
        if (actorKey == null) {
            return ActorMailboxConfig.DEFAULT;
        }
        return new ActorMailboxConfig(
                mailboxLifecyclePolicyOf(actorKey),
                mailboxCapacityOf(actorKey),
                typePermit,
                actorFactoryOf(actorKey)
        );
    }

    /**
     * 继承类可按 key 返回业务 actor 工厂。我留这个钩子，是为了让有状态 actor 只在这一处被创建。
     * <p>
     * 默认返回 null，表示该模块使用<b>无状态 actor</b>：回收时直接摘除，不执行 passivation，零额外开销。
     * 有状态模块请继承 {@link StatefulActorTypeEntry}，它已把本钩子绑定到
     * {@link StatefulActorTypeEntry#createActor(ActorKey)}。
     */
    protected ActorFactory<?> actorFactoryOf(ActorKey actorKey) {
        return null;
    }

    /**
     * 校验 actorId 的 type 段与入口声明的类型一致。我要求一个 module 只处理一种 type，混了就是调用方拼错。
     * <p>
     * module 已经唯一决定入口类与 actor 类型，所以 type 段<b>不参与分派</b>；它的作用是自检与日志定位：
     * 若传进来的 key 与入口声明不符，立刻失败，而不是让后续逻辑带着错误的身份继续跑。
     * {@link StatefulActorTypeEntry#createActor(ActorKey)} 应在实现的第一行调用它。
     *
     * @throws IllegalArgumentException key 为空或 type 不符
     */
    protected final void requireActorType(ActorKey actorKey, String expectedType) {
        if (actorKey == null || !expectedType.equals(actorKey.variant())) {
            throw new IllegalArgumentException(
                    "actor key type mismatch: actorId=" + (actorKey == null ? null : actorKey.encode())
                            + ", expectedType=" + expectedType);
        }
    }

    /**
     * 使用结构化 key 提交。关闭语义取自 {@link #defaultShutdownDisposition(ActorKey)}（默认必须消费）。
     *
     * @throws java.util.concurrent.RejectedExecutionException 邮箱满 / runtime 已关闭 / 邮箱持续被回收
     */
    protected final void submit(ActorKey actorKey, Runnable action) {
        submitByPolicy(actorKey, action, defaultShutdownDisposition(actorKey));
    }

    /**
     * 使用结构化 key 提交"关闭时可丢弃"的消息。
     * <p>
     * 我要求显式选它：可丢是业务决定，不是框架默认。
     *
     * @throws java.util.concurrent.RejectedExecutionException 邮箱满 / runtime 已关闭 / 邮箱持续被回收
     */
    protected final void submitDroppable(ActorKey actorKey, Runnable action) {
        submitByPolicy(actorKey, action, ActorShutdownDisposition.DISCARD_ON_SHUTDOWN);
    }

    /**
     * 使用结构化 key 提交，<b>邮箱满时按 {@code retry} 有界重试</b>。
     * <p>
     * 它是 {@link #submit(ActorKey, Runnable)} 的可选加强版而不是默认行为：重试会占用
     * <b>调用方线程</b>（{@code parkNanos}，上界见 {@link ActorSubmitRetry}），
     * 所以只在"这条消息一条都不能少、且晚几十毫秒无所谓"的写路径上才该用。
     * 重试耗尽后抛出的异常与不重试时逐字相同，因此把原有调用点换成这一版，
     * 已有的 {@code catch (RejectedExecutionException)} 分支不用改。
     * <p>
     * 只对「邮箱满」重试：runtime 已关闭、邮箱持续被回收这两类再等也不会变，立刻抛出。
     *
     * @throws java.util.concurrent.RejectedExecutionException 邮箱满（重试耗尽后）/ runtime 已关闭 / 邮箱持续被回收
     */
    protected final void submit(ActorKey actorKey, Runnable action, ActorSubmitRetry retry) {
        submitByPolicy(actorKey, action, defaultShutdownDisposition(actorKey), retry);
    }

    /**
     * 使用结构化 key 发起调用。关闭语义取自 {@link #defaultShutdownDisposition(ActorKey)}（默认必须消费）。
     *
     * @return 结果 future；邮箱满 / runtime 已关闭 / 邮箱持续被回收时返回<b>已失败</b>的 future
     */
    protected final <T> CompletableFuture<T> invoke(ActorKey actorKey, Supplier<T> action) {
        return invokeByPolicy(actorKey, action, defaultShutdownDisposition(actorKey));
    }

    /**
     * 使用结构化 key 发起"关闭时可丢弃"的调用。我同样要求显式选择。
     *
     * @return 结果 future；邮箱满 / runtime 已关闭 / 邮箱持续被回收时返回<b>已失败</b>的 future
     */
    protected final <T> CompletableFuture<T> invokeDroppable(ActorKey actorKey, Supplier<T> action) {
        return invokeByPolicy(actorKey, action, ActorShutdownDisposition.DISCARD_ON_SHUTDOWN);
    }

    private void submitByPolicy(ActorKey actorKey, Runnable action, ActorShutdownDisposition shutdownDisposition) {
        // 我直接把 Runnable 交给运行时，不再经过 ActorMessageAdapters 包装一层。
        ActorManager.INSTANCE.submit(actorKey, action, shutdownDisposition);
    }

    private void submitByPolicy(
            ActorKey actorKey,
            Runnable action,
            ActorShutdownDisposition shutdownDisposition,
            ActorSubmitRetry retry
    ) {
        ActorManager.INSTANCE.submit(actorKey, action, shutdownDisposition, retry);
    }

    private <T> CompletableFuture<T> invokeByPolicy(
            ActorKey actorKey,
            Supplier<T> action,
            ActorShutdownDisposition shutdownDisposition
    ) {
        return ActorManager.INSTANCE.submit(actorKey, action, shutdownDisposition);
    }

    /**
     * 默认关闭语义：取本类型 lane 的默认值。
     * <p>
     * {@code BEST_EFFORT} 默认可丢，{@code CRITICAL} / {@code NORMAL} 默认必须消费。
     * {@code CRITICAL} 还会在提交期拒绝显式的 {@code DISCARD_ON_SHUTDOWN}（见 {@code ActorRuntime}），
     * 所以子类把它改成可丢也不会让关键消息被静默丢弃。
     */
    protected ActorShutdownDisposition defaultShutdownDisposition(ActorKey actorKey) {
        return lane.defaultShutdownDisposition();
    }

    /**
     * 默认关闭语义。我让它返回 {@link ActorShutdownDisposition#MUST_CONSUME}：关服时宁可多消费。
     * <p>
     * 这是<b>唯一</b>的关闭语义钩子；原来那套"关键/非关键级别"已删除——它只影响跨 actor 队列顺序，
     * 而默认全关键会让 ready 队列退化成 LIFO（详见 actor-virtual 模块文档）。
     */

    /**
     * <b>本模块的额度自动扩容策略</b>。默认 {@link ActorPermitExpansionPolicy#none()}：不扩容。
     * <p>
     * <b>为什么默认关闭</b>：额度是"按模块分配窗口"的手段，自动改动让容量变得不可预期；
     * 而 {@code denied} 的含义随时段变化（压测期与低谷期看到同一条数，结论并不一样）。
     * 打开它等于声明"这个模块宁可多吃窗口，也不要被额度挡住"。
     * <p>
     * <b>上限怎么给</b>：{@code of(maxPermits)} 的 {@code maxPermits} 是模块自己的天花板；
     * 实际扩容还会被「该档位 {@code Σ(额度) <= 窗口}」再夹一次（更小的那个生效）。
     * 被夹住说明窗口已经分完 —— 那是抬窗口的信号，不是继续调这个数的信号。
     * <p>
     * <b>何时被调用</b>：不在构造期，而是在 {@code TypePermitReporter} 每次发现
     * {@code denied > 0} 之后（周期线程）。所以这里可以安全地读子类字段。
     * <pre>{@code
     * @Override
     * protected ActorPermitExpansionPolicy modulePermitExpansionPolicy() {
     *     return ActorPermitExpansionPolicy.of(512);
     * }
     * }</pre>
     */
    protected ActorPermitExpansionPolicy modulePermitExpansionPolicy() {
        return ActorPermitExpansionPolicy.none();
    }

    /**
     * <b>声明本模块某 actor 的生命周期策略</b>（要不要回收、按什么判据回收）。
     * <p>
     * <b>默认返回 {@code null} = 不表态</b>：交给档位默认策略（{@code actor_runtime.xml} 的
     * {@code lifecycle}）。想回收就在本方法里返回具体策略 —— 它是<b>唯一的</b>按 actor 定制入口。
     * <p>
     * <b>维度（用户 / 服）由本方法自己判断</b>：{@code actorKey} 里能读到 module / type / id，
     * 怎么区分是业务的事。框架<b>不</b>提供"维度"这个概念 —— 曾经有过一张
     * {@code ActorScope → 策略} 的进程级注册表，2026-09-24 删除：它带来 3 个类型 + 2 个进程级静态状态，
     * 而业务侧零使用。判断维度需要业务知识（例如"系统对象 id 固定为 0"），
     * 放在这里比放在框架的注册表里更直白。
     * <pre>{@code
     * // 例：同 module 同 type，按 id 语义区分（系统对象 id 固定为 0）
     * @Override
     * protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
     *     return actorKey.id() == SYSTEM_OWNER_ID
     *             ? ActorLifecyclePolicy.ALWAYS_ALIVE
     *             : ActorLifecyclePreset.IDLE_30_MIN;
     * }
     *
     * // 例：按 type 区分，且时长由业务自己给（不占枚举档位）
     * @Override
     * protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
     *     return SwornActorKey.TYPE_USER.equals(actorKey.variant())
     *             ? new ActorIdleTimeoutPolicy("user-idle-45min", Duration.ofMinutes(45))
     *             : ActorLifecyclePolicy.ALWAYS_ALIVE;
     * }
     * }</pre>
     * <p>
     * 注意 {@code null} 与 {@link ActorLifecyclePolicy#ALWAYS_ALIVE} 的区别：
     * 前者是"我不表态"（交给档位默认），后者是"这个 actor 明确不回收"。
     * <p>
     * <b>维度识别与在线判断都由业务实现</b>：见 {@link #isSubjectRecyclable(long)}（留空方法）
     * 与 {@link ActorSubjectOfflinePolicy}。"框架要不要维护一张按维度注册的在线表"已决定为
     * <b>不做</b>（2026-09-24：3 个类型 + 2 个进程级静态状态，而业务侧零使用，见 {@code archive/module-docs/actor-virtual/actor-stateful-design.md} §25.7）。
     * <p>
     * <b>可抄的完整接线</b>（"用户在线就不回收"）：
     * 业务侧接线主实现见 {@code mainserver}；可抄的完整示例见
     * {@code game-platform/engine-demo/.../demo/actor/UserOnlineLifecycleEntry.java}；
     * 端到端守卫是 {@code ActorSubjectOnlineTransitionTest}（在线不被收、标离线后必须被收）。
     */
    protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
        return null;
    }

    /**
     * <b>主体（用户）现在能不能被回收</b>。我留成空方法：判据只有业务知道，框架不替它猜。
     * <p>
     * 它是"主体离线回收"的判据落点，配合 {@link ActorSubjectOfflinePolicy} 使用：
     * <pre>{@code
     * @Override
     * protected ActorLifecyclePolicy mailboxLifecyclePolicyOf(ActorKey actorKey) {
     *     return actorKey.id() == SYSTEM_OWNER_ID
     *             ? ActorLifecyclePolicy.ALWAYS_ALIVE
     *             : ActorSubjectOfflinePolicy.of("user-offline-5min", actorKey.id(), this::isSubjectRecyclable);
     * }
     *
     * @Override
     * protected boolean isSubjectRecyclable(long subjectId) {
     *     // 业务事实：心跳 / 会话生命周期 / 登出时间戳 —— 缓冲期也在这里表达
     *     return userService.offlineDuration(subjectId) >= Duration.ofMinutes(5);
     * }
     * }</pre>
     * <p>
     * <b>默认返回 {@code false}（= 不回收）</b>：安全侧。注意它的语义是"没实现就没有主体离线回收"，
     * 而不是"回收被静默关掉"—— 因为必须由业务在 {@link #mailboxLifecyclePolicyOf(ActorKey)} 里
     * 显式把本方法接进策略，没接线时不会有任何 actor 用这条判据。
     * <p>
     * <b>实现它时的三条约束</b>（详见 {@link ActorSubjectOfflinePolicy} 的类注释）：
     * <ol>
     *   <li>必须是非阻塞的<b>本地</b>查询 —— 它在共享回收线程上同步执行，查库 / RPC 会拖住所有档位；</li>
     *   <li>判据是"<b>主体</b>能不能回收"，不是"这个 actor 自己是否存活"
     *       （用户本身也是一个 actor，用被回收对象的状态决定回收自相矛盾）；</li>
     *   <li>返回 true 只是"允许回收"，不是"立刻消失"（邮箱忙 / 需 passivation 都会延后）。</li>
     * </ol>
     *
     * @param subjectId 该 actor 绑定的主体 id（{@code actorKey.id()}，用户维度即 userId）
     * @return true = 允许回收该主体的 actor
     */
    protected boolean isSubjectRecyclable(long subjectId) {
        return false;
    }

    /**
     * 继承类可按 key 返回 actor 邮箱容量。我用 &gt;0 表示生效、&lt;=0 表示走 runtime 默认值。
     * <p>
     * 默认读取本入口所属 runtime 档位的默认邮箱容量。
     */
    protected int mailboxCapacityOf(ActorKey actorKey) {
        return ActorRuntimeConfig.getInstance().mailboxCapacity(lane);
    }

    /**
     * cap 选择结果：0 表示共享 lane，不创建类型许可。
     */
    record CapResolution(int cap, String source) {
    }
}