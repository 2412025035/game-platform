package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ActorManager;

import com.zyd.game.actor.pool.internal.ModulePermitGate;
import com.zyd.game.actor.pool.internal.ModulePermitReporter;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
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
 * 使用禁忌：
 * - <b>不要在消息体里阻塞等待其它 actor 的 {@code invoke*} 结果</b>
 * （例如 {@code invokeCritical(...).get()}）：这会占用并发窗口，并可能在互相等待时互相饿死；
 * 需要二次投递时请用 {@code thenAccept}/{@code thenRun} 之类的异步回调继续提交；
 * - 不要在消息体里执行长耗时阻塞操作（会长期占用窗口与工作线程），必要时拆成多条消息。
 */
public abstract class ModuleActorEntry {

    /**
     * 传给构造器的哨兵：<b>本模块的并发额度由配置决定</b>。我要求额度走"覆盖 → 默认"这条链，而不是写死数字。
     * <p>
     * 为什么用负数而不是 0：{@code 0} 在框架里是"明确的非法值"（额度 0 会让该模块所有消息
     * 永久阻塞，见 {@link ActorManager#modulePermit}），保留了它的告警含义；
     * 负数则明确表示"这里没有声明数字，去配置里解析"。
     * <p>
     * 用法（模块入口构造器里）：
     * <pre>{@code
     * super(MODULE, ActorRuntimeProfile.SWORN, SwornTeamActor.class, MODULE_PERMIT_FROM_CONFIG);
     * }</pre>
     * 与 {@code mailboxCapacityOf} 返回 {@code <= 0} 表示"用 runtime 档位默认值"是同一套思路。
     */
    public static final int MODULE_PERMIT_FROM_CONFIG = -1;

    /**
     * 已经为哪些模块打过"配置里的 {@code <Module>} 与本模块名只差一点"的 WARN。
     * <p>
     * 去重是必须的：{@code resolvePermit} 在构造器与 {@link #ensureRegistered()} 两条路径上都会走到，
     * 而同一模块可能被重复登记。每个模块只该看到一条。
     */
    private static final Set<String> WARNED_NEAR_MISS_MODULE = ConcurrentHashMap.newKeySet();

    /**
     * 本入口登记的模块名。我把 actorId 的第一段就定义成它：额度与路由都按这一段落组。
     */
    private final String module;
    /**
     * 本入口所属模块绑定的 runtime 档位。我用它决定这个模块跟谁共享窗口。
     */
    private final ActorRuntimeProfile runtimeProfile;
    /**
     * 模块级并发许可。我按 module 全进程共享：同一模块的多个入口不会各拿一份额度。
     */
    private final ModulePermitGate modulePermit;

    /**
     * 使用全局 runtime 档位创建模块入口。我给这个重载，是因为大多数模块不需要独占一档。
     *
     * @param maxConcurrentTasks 模块并发额度，必须 &gt;= 1；
     *                           或 {@link #MODULE_PERMIT_FROM_CONFIG} 表示由配置决定
     */
    protected ModuleActorEntry(String module, int maxConcurrentTasks) {
        this(module, ActorRuntimeProfile.GLOBAL, maxConcurrentTasks);
    }

    /**
     * 指定 runtime 档位创建模块入口。我给热点模块这个重载，让它们独占一档。
     * <p>
     * 热点模块可通过 {@link ActorRuntimeProfile#SWORN} 使用独立 runtime，避免占满全局并发。
     * <p>
     * <b>一个 module 只能有一个入口类</b>：登记时会把 {@code getClass()} 一并记下，同名 module 被另一个
     * 入口类登记会直接失败（否则 actor 工厂会被静默覆盖，{@link StatefulModuleActorEntry} 的注入类型
     * 就不再可信）。因此入口必须是<b>具名类</b>，不要写成匿名类/lambda —— 那样每次实例化都是不同的 Class。
     *
     * @param maxConcurrentTasks 模块并发额度上限，必须 &gt;= 1；{@code <= 0} 且非
     *                           {@link #MODULE_PERMIT_FROM_CONFIG} 会直接抛异常。
     *                           传 {@link #MODULE_PERMIT_FROM_CONFIG} 时按
     *                           {@code <Module name="本模块名"/>} 覆盖 → {@code Common} 默认值解析
     *                           （见 {@link ActorRuntimeConfig#moduleMaxConcurrentTasks(String)}），
     *                           这是"按模块分配资源"的入口。
     *                           <b>解析出的值逐字生效</b>（2026-09-21 改，不再被窗口按分母收敛）；
     *                           取而代之的是 {@link ActorManager#modulePermit} 的预算校验：
     *                           同一档位 {@code Σ(额度) <= 窗口}，否则登记期直接抛异常。
     *                           这条校验就是"单个模块吃不满窗口"的保证。
     */
    @SuppressWarnings("this-escape")
    protected ModuleActorEntry(String module, ActorRuntimeProfile runtimeProfile, int maxConcurrentTasks) {
        this.module = module;
        this.runtimeProfile = runtimeProfile == null ? ActorRuntimeProfile.GLOBAL : runtimeProfile;
        // 我先登记模块所属档位：预算校验（Σ额度 <= 窗口）要按该档位的窗口算。
        ActorManager.INSTANCE.registerModule(module, this.runtimeProfile, this::resolveMailboxConfig, getClass());
        // 许可按 module 共享。我保证多个入口注册同一 module 时不会互相覆盖。
        ResolvedPermit resolved = resolvePermit(module, maxConcurrentTasks);
        this.modulePermit = ActorManager.INSTANCE.modulePermit(module, resolved.request());
        // 我要求打完这行日志：只有这样，运维/压测报告才能回答"这个模块到底拿到了多少额度、是哪儿来的"。
        // 过去只能靠"配了多少"猜，而配置值与实际生效值可能被旧版的窗口收敛拉开 —— 现在额度逐字生效，
        // 但"这个数来自代码还是配置"仍然是排查时必须先知道的事实。
        ActorLog.defaultLog.info(
                "<ModuleActorEntry> module permit ready, module={}, requested={}, effective={}, source={}, profile={}",
                module, resolved.request(), modulePermit.maxConcurrentTasks(), resolved.source(), this.runtimeProfile);
        // 我在这里顺带启动"每模块额度使用情况"的周期上报：它幂等，只需启动一次。
        // 放这里而不是让各服务端自己起：模块登记是<b>所有</b>服务端都会走的路（主服、跨服、压测端），
        // 挂在它上面才能保证"有模块就有观测"，不会出现某个服务端忘了接。
        ModulePermitReporter.startIfNeeded();
    }

    /**
     * 解析"这次要申请多少额度"，并记住这个数字的来源。
     * <p>
     * 三条规则（先后即优先级）：
     * <ol>
     *   <li>构造器给了显式数字 → 用它。理由：代码里写死的数字是模块作者"我知道它要多少"的声明，
     *       不该被配置文件悄悄改掉（否则会出现"配置改了没生效"的幽灵，排查成本极高）；</li>
     *   <li>构造器给 {@link #MODULE_PERMIT_FROM_CONFIG} 且 {@code <Module>} 里有本模块 →
     *       用覆盖值（这是调参时要动的那个值）；</li>
     *   <li>否则用 {@code Common.moduleMaxConcurrentTasks} 默认值。</li>
     * </ol>
     */
    private static ResolvedPermit resolvePermit(String module, int maxConcurrentTasks) {
        if (maxConcurrentTasks != MODULE_PERMIT_FROM_CONFIG) {
            return new ResolvedPermit(maxConcurrentTasks, "explicit(code)");
        }
        ActorRuntimeConfig config = ActorRuntimeConfig.getInstance();
        ResolvedPermit resolved = new ResolvedPermit(
                config.moduleMaxConcurrentTasks(module),
                config.modulePermitSource(module));
        String nearMiss = nearMissConfiguredModule(module, resolved.source(), config.modulePermitOverrides().keySet());
        if (nearMiss != null && WARNED_NEAR_MISS_MODULE.add(module)) {
            ActorLog.defaultLog.warn(
                    "<ModuleActorEntry> 配置里的 <Module> 与本模块名只差一点，这条覆盖不会生效"
                            + "（额度仍用 Common.moduleMaxConcurrentTasks）：registered={}, configured={},"
                            + " effective={}, 配置里全部 <Module>={}；多半是模块名写错了",
                    module, nearMiss, resolved.request(), config.modulePermitOverrides().keySet());
        }
        return resolved;
    }

    /**
     * 判据：本模块是否应该收到"配置里的 {@code <Module>} 名字写错了"的告警；是则返回那个接近的名字。
     * <p>
     * <b>为什么这条告警必须存在且必须无条件打</b>：框架里本来有一条"配置的 {@code <Module>}
     * 没有任何模块登记"的告警（{@code ModulePermitReporter.warnUnmatchedModulesOnce}），
     * 但它只跑在<b>周期上报</b>里，而周期上报被 {@code ActorObservation.ENABLED} 门控、<b>默认关闭</b> ——
     * 于是默认部署下，{@code <Module name="ms_sesion">} 这种笔误<b>一个字都不会提示</b>：
     * 覆盖不生效、额度仍是 {@code Common} 默认值，而启动日志
     * {@code source=default(Common)} 与"故意没配"完全一样。这也是"配了没生效"里最难查的一种，
     * 因为它连"配了"这个事实都看不出来。
     * <p>
     * <b>三条同时满足才告警，所以不会变成噪声</b>：
     * <ol>
     *   <li>本模块确实要求"额度由配置决定"（{@code source} 不是 override）。
     *       代码里写了显式数字的模块，配置里本来就不该有它；</li>
     *   <li>配置里没有任何一条匹配本模块名（否则 {@code source} 就是 override 了）；</li>
     *   <li>配置里有一条与本模块名<b>只差一点</b>（判据见 {@code ActorRuntimeConfigParser.closestName}）。
     *       只是"没配"的模块不会命中这一条。</li>
     * </ol>
     * <p>
     * <b>为什么不能升级成启动失败</b>：它只是一个猜测（名字接近 ≠ 一定是笔误），
     * 而"故意只给部分模块配额度、其余走默认"是合法用法。这一点与属性名写错不同 ——
     * 属性名写错可以确定那个键永远读不到，而模块名接近只是"很可能"。
     * <p>
     * 抽成纯函数（不读单例、不打日志）是为了能直接断言这三条门控，
     * 而不必去启动 runtime、抓日志输出。
     *
     * @param module            正在登记的模块名
     * @param source            额度来源（{@code "override(<Module>)"} / {@code "default(Common)"}）
     * @param configuredModules 配置里全部 {@code <Module name>}
     * @return 配置里那个"只差一点"的名字；不该告警时返回 {@code null}
     */
    static String nearMissConfiguredModule(String module, String source, Set<String> configuredModules) {
        if (source == null || source.startsWith("override")) {
            return null;
        }
        return ActorRuntimeConfigParser.closestName(configuredModules, module);
    }

    /**
     * "申请多少额度" + "这个数从哪来"。我要求来源一路带出来：报告里"128（default）"与
     * "128（override）"是两件不同的事 —— 后者才是有人特意调过。
     */
    private record ResolvedPermit(int request, String source) {
    }

    /**
     * 显式（重复）登记本模块。我让它幂等：重复登记不该报错，也不该换掉已有绑定。
     * <p>
     * 构造时已经登记过一次，本方法供<b>启动路径</b>显式调用，把登记时机从"谁先碰到入口类"
     * 变成确定的启动步骤；同一入口类重复登记是允许的，被其它入口类占用则直接失败。
     */
    public final void ensureRegistered() {
        ActorManager.INSTANCE.registerModule(module, runtimeProfile, this::resolveMailboxConfig, getClass());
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
    public final int shutdownModule() {
        return ActorManager.INSTANCE.unregisterModule(module, getClass());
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
                modulePermit,
                actorFactoryOf(actorKey)
        );
    }

    /**
     * 继承类可按 key 返回业务 actor 工厂。我留这个钩子，是为了让有状态 actor 只在这一处被创建。
     * <p>
     * 默认返回 null，表示该模块使用<b>无状态 actor</b>：回收时直接摘除，不执行 passivation，零额外开销。
     * 有状态模块请继承 {@link StatefulModuleActorEntry}，它已把本钩子绑定到
     * {@link StatefulModuleActorEntry#createActor(ActorKey)}。
     */
    protected ActorFactory<?> actorFactoryOf(ActorKey actorKey) {
        return null;
    }

    /**
     * 校验 actorId 的 type 段与入口声明的类型一致。我要求一个 module 只处理一种 type，混了就是调用方拼错。
     * <p>
     * module 已经唯一决定入口类与 actor 类型，所以 type 段<b>不参与分派</b>；它的作用是自检与日志定位：
     * 若传进来的 key 与入口声明不符，立刻失败，而不是让后续逻辑带着错误的身份继续跑。
     * {@link StatefulModuleActorEntry#createActor(ActorKey)} 应在实现的第一行调用它。
     *
     * @throws IllegalArgumentException key 为空或 type 不符
     */
    protected final void requireActorType(ActorKey actorKey, String expectedType) {
        if (actorKey == null || !expectedType.equals(actorKey.type())) {
            throw new IllegalArgumentException(
                    "actor key type mismatch: actorId=" + (actorKey == null ? null : actorKey.encode())
                            + ", expectedType=" + expectedType);
        }
    }

    /**
     * 使用结构化 key 提交。级别与可丢性我交给下方钩子决定，调用点不必重复声明。
     * <p>
     * 消息级别取自 {@link #defaultMessageLevel(ActorKey)}，关闭语义取自
     * {@link #defaultShutdownDisposition(ActorKey, ActorMessageLevel)}。
     *
     * @throws java.util.concurrent.RejectedExecutionException 邮箱满 / runtime 已关闭 / 邮箱持续被回收
     */
    protected final void submit(ActorKey actorKey, Runnable action) {
        ActorMessageLevel level = defaultMessageLevel(actorKey);
        submitByPolicy(
                actorKey,
                action,
                level,
                defaultShutdownDisposition(actorKey, level)
        );
    }

    /**
     * 使用结构化 key 提交关键消息。我单列它，是为了让"不能降级"在调用点就看得出来。
     *
     * @throws java.util.concurrent.RejectedExecutionException 邮箱满 / runtime 已关闭 / 邮箱持续被回收
     */
    protected final void submitCritical(ActorKey actorKey, Runnable action) {
        submitByPolicy(
                actorKey,
                action,
                ActorMessageLevel.CRITICAL,
                criticalShutdownDisposition(actorKey)
        );
    }

    /**
     * 使用结构化 key 提交非关键消息。我给通知类操作用它，让它们让出调度优先级。
     *
     * @throws java.util.concurrent.RejectedExecutionException 邮箱满 / runtime 已关闭 / 邮箱持续被回收
     */
    protected final void submitNonCritical(ActorKey actorKey, Runnable action) {
        submitByPolicy(
                actorKey,
                action,
                ActorMessageLevel.NON_CRITICAL,
                nonCriticalShutdownDisposition(actorKey)
        );
    }

    /**
     * 使用结构化 key 提交"关闭时可丢弃"的非关键消息。我要求显式选它：可丢是业务决定。
     *
     * @throws java.util.concurrent.RejectedExecutionException 邮箱满 / runtime 已关闭 / 邮箱持续被回收
     */
    protected final void submitDroppable(ActorKey actorKey, Runnable action) {
        submitByPolicy(
                actorKey,
                action,
                ActorMessageLevel.NON_CRITICAL,
                ActorShutdownDisposition.DISCARD_ON_SHUTDOWN
        );
    }

    /**
     * 使用结构化 key 发起关键调用。我要求有返回值的调用也默认关键：结果缺失往往比慢更糟。
     *
     * @return 结果 future；邮箱满 / runtime 已关闭 / 邮箱持续被回收时返回<b>已失败</b>的 future
     */
    protected final <T> CompletableFuture<T> invokeCritical(ActorKey actorKey, Supplier<T> action) {
        return invokeByPolicy(
                actorKey,
                action,
                ActorMessageLevel.CRITICAL,
                criticalShutdownDisposition(actorKey)
        );
    }

    /**
     * 使用结构化 key 发起非关键调用。我给可降级的查询留这条路。
     *
     * @return 结果 future；邮箱满 / runtime 已关闭 / 邮箱持续被回收时返回<b>已失败</b>的 future
     */
    protected final <T> CompletableFuture<T> invokeNonCritical(ActorKey actorKey, Supplier<T> action) {
        return invokeByPolicy(
                actorKey,
                action,
                ActorMessageLevel.NON_CRITICAL,
                nonCriticalShutdownDisposition(actorKey)
        );
    }

    /**
     * 使用结构化 key 发起"关闭时可丢弃"的非关键调用。我同样要求显式选择。
     *
     * @return 结果 future；邮箱满 / runtime 已关闭 / 邮箱持续被回收时返回<b>已失败</b>的 future
     */
    protected final <T> CompletableFuture<T> invokeDroppable(ActorKey actorKey, Supplier<T> action) {
        return invokeByPolicy(
                actorKey,
                action,
                ActorMessageLevel.NON_CRITICAL,
                ActorShutdownDisposition.DISCARD_ON_SHUTDOWN
        );
    }

    private void submitByPolicy(
            ActorKey actorKey,
            Runnable action,
            ActorMessageLevel level,
            ActorShutdownDisposition shutdownDisposition
    ) {
        // 我直接把 Runnable 交给运行时，不再经过 ActorMessageAdapters 包装一层。
        ActorManager.INSTANCE.submit(actorKey, action, level, shutdownDisposition);
    }

    private <T> CompletableFuture<T> invokeByPolicy(
            ActorKey actorKey,
            Supplier<T> action,
            ActorMessageLevel level,
            ActorShutdownDisposition shutdownDisposition
    ) {
        return ActorManager.INSTANCE.submit(actorKey, action, level, shutdownDisposition);
    }

    /**
     * 默认消息级别。我让它返回 {@link ActorMessageLevel#CRITICAL}，子类可按 key 覆盖。
     */
    protected ActorMessageLevel defaultMessageLevel(ActorKey actorKey) {
        return ActorMessageLevel.CRITICAL;
    }

    /**
     * 默认关闭语义。我让它返回 {@link ActorShutdownDisposition#MUST_CONSUME}：关服时宁可多消费。
     */
    protected ActorShutdownDisposition defaultShutdownDisposition(ActorKey actorKey, ActorMessageLevel level) {
        return ActorShutdownDisposition.MUST_CONSUME;
    }

    /**
     * 关键消息的默认关闭语义。我让它返回 {@link ActorShutdownDisposition#MUST_CONSUME}。
     */
    protected ActorShutdownDisposition criticalShutdownDisposition(ActorKey actorKey) {
        return ActorShutdownDisposition.MUST_CONSUME;
    }

    /**
     * 非关键消息的默认关闭语义。我让它返回 {@link ActorShutdownDisposition#DISCARD_ON_SHUTDOWN}，
     * （非关键消息允许在关闭阶段被丢弃）。
     */
    protected ActorShutdownDisposition nonCriticalShutdownDisposition(ActorKey actorKey) {
        return ActorShutdownDisposition.DISCARD_ON_SHUTDOWN;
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
     *     return SwornActorKey.TYPE_USER.equals(actorKey.type())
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
     * <b>不做</b>（2026-09-24：3 个类型 + 2 个进程级静态状态，而业务侧零使用，见 §25.7）。
     * <p>
     * <b>可抄的完整接线</b>（"用户在线就不回收"）：
     * {@code platform/engine-demo/.../demo/actor/UserOnlineLifecycleEntry.java}；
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
        return ActorRuntimeConfig.getInstance().mailboxCapacity(runtimeProfile);
    }
}