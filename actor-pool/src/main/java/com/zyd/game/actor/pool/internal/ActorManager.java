package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorAction;
import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorMailboxConfig;
import com.zyd.game.actor.pool.ActorMailboxConfigResolver;
import com.zyd.game.actor.pool.ActorMessage;
import com.zyd.game.actor.pool.ActorPermitExpansion;
import com.zyd.game.actor.pool.ActorPermitExpansionPolicy;
import com.zyd.game.actor.pool.ActorQuery;
import com.zyd.game.actor.pool.ActorRuntimeConfig;
import com.zyd.game.actor.pool.ActorLane;
import com.zyd.game.actor.pool.ActorRuntimeStats;
import com.zyd.game.actor.pool.ActorScope;
import com.zyd.game.actor.pool.ActorShutdownDisposition;
import com.zyd.game.actor.pool.ActorSubmitRetry;
import com.zyd.game.actor.pool.ActorTask;
import com.zyd.game.actor.pool.ManagedActor;
import com.zyd.game.actor.pool.ActorTypeEntry;
import com.zyd.game.actor.pool.TypePermitStats;
import com.zyd.game.actor.pool.StatefulActorTypeEntry;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 公共 actor 门面（进程内单例）。我把它做成<b>包内实现</b>：业务只能通过 {@link ActorTypeEntry} 提交，绕不过模块契约。
 * <p>
 * 为什么本类不声明 {@code public}：它只被本包（入口模板、运行时、单测）使用，包外零引用；
 * 对外入口是 {@link ActorTypeEntry} / {@link StatefulActorTypeEntry}。
 * 早先它声明为 public，却同时被 {@code package-info} 描述为"内部实现" —— 注释与代码不一致，
 * 且会给业务一种"可以直接用 ActorManager 提交"的错觉（那会绕过模块契约与结构化 key）。
 * <p>
 * 职责：
 * <ul>
 *   <li>按 actorId 的 module 前缀，把提交路由到对应 {@link ActorLane} 的 runtime；</li>
 *   <li>按需创建 runtime；<b>未登记的 module 提交时直接失败</b>（不静默回退到全局档位）；</li>
 *   <li>把"模块登记 / 额度预算校验 / 注销守卫"委托给 {@link TypeRegistry} ——
 *       那三条不变量（一个 module 一个入口类、Σ额度 ≤ 窗口、注销后遗留邮箱）都收在那里，
 *       本类只剩路由与转发。</li>
 * </ul>
 * 使用注意：提交方法只负责"入队 + 请求调度"，不等待消息执行结果。
 */
public class ActorManager {
    /**
     * 全局 ActorManager 单例入口。我把它包在内部类里，避免与实例字段混排。
     */
    public static final ActorManager INSTANCE = SharedManager.INSTANCE;
    /**
     * 模块登记表与额度表（含自己的锁与预算校验）。我把"一个 module 一个入口类"、
     * "Σ额度 ≤ 窗口"、"注销后遗留邮箱守卫"三条不变量都收在那里 ——
     * 本类只负责"按 actorId 路由到 runtime"与"转发提交"。
     */
    private final TypeRegistry registry = new TypeRegistry();
    /**
     * lane → runtime 实例。已登记的 lane 在构造时全部创建（含空 lane）：
     * 空 lane 的成本只是几十 KB + 一个调度器，但「类型出现时直接声明 lane 即可」不需要改启动流程。
     */
    private final Map<ActorLane, ActorRuntime> runtimes = new ConcurrentHashMap<>();

    private ActorManager() {
        // 已登记的 lane 全部创建：lane 的窗口与回收策略在启动期就要生效（配置错误早暴露），
        // 也保证监控/诊断在任何类型登记之前就能看到它们。
        // 用 registered() 而不是写死三个：下游用 ActorLane.define 登记的 lane 也要建池，
        // 否则那个 lane 的提交会因为「没有 runtime」而失败。
        for (ActorLane lane : ActorLane.registered()) {
            runtime(lane);
        }
    }

    /**
     * 解析原始 actorId 的 actorType。无法解析时返回 {@code null}，调用方会以「类型未登记」直接失败，
     * 因此格式非法的 actorId 不会被静默接受。
     */
    public static String actorTypeOf(String actorId) {
        ActorKey actorKey = ActorKey.decode(actorId);
        return actorKey == null ? null : actorKey.actorType();
    }

    /**
     * 取（必要时创建）指定档位的 runtime，并挂上统一的 mailbox 参数解析器。我让"创建"只在这一处发生。
     * <p>
     * 若映射里的 runtime 已关闭（例如被 {@link #shutdown()} 关过），<b>重建一个新实例接管</b>：
     * 关闭后的 runtime 是终态（dispatcher executor 已 shutdownNow、标志位已置位，不可逆），
     * 而"换个实例"不需要复位任何状态，语义也更清晰 —— 重建后邮箱与 actor 状态为空，
     * 有状态 actor 的状态由关闭流程的 passivation 负责落库（见 ActorRuntime#shutdownGracefully）。
     * <p>
     * 用 {@code compute} 而不是"先 get 再 put"：并发调用只会创建一个新实例，
     * 不会出现两个 dispatcher 同时服务同一档位。
     * <p>
     * <b>试过并回滚（2026-11-10，负结果）</b>：本方法在每一次提交上被调用，所以曾怀疑
     * {@code compute} 的桶锁是热路径成本，改成"先 {@code get} 快路径、只有 null/已关闭才
     * {@code compute}"。<b>实测无可测差异</b>（{@code ActorThroughputBench}，4 驱动 / 256 actor /
     * 窗口 384 / 5s × 3 次）：spread 1 245 182 → 1 275 217（+2.4%，在 14.8% 极差内）、
     * single 1 980 478 → 1 951 093（−1.5%，在 14.6% 极差内）。
     * 结论：CHM 在"key 已存在"时的 {@code compute} 并不构成瓶颈，<b>别为它加分支</b>。
     */
    private ActorRuntime runtime(ActorLane lane) {
        return runtimes.compute(lane, (key, current) -> {
            if (current != null && !current.isShutdown()) {
                return current;
            }
            ActorRuntime created = ActorRuntimeFactory.createRuntime(key);
            // 统一挂上「按 actorId 找解析器」的两条链：mailbox 参数与归属域。
            created.setMailboxConfigResolver(this::resolveMailboxConfig);
            created.setScopeResolver(this::resolveScope);
            if (current != null) {
                ActorLog.defaultLog.warn(
                        "<ActorManager> recreate runtime for closed lane, lane={}", key);
            }
            return created;
        });
    }

    /**
     * 按 module 路由到对应 runtime。我要求 module 必须已登记：未登记直接失败，不静默落到默认档位。
     * <p>
     * <b>未登记的 module 直接失败</b>，不再静默回退到全局档位：回退会让"档位、模块许可、邮箱参数
     * （含有状态 actor 工厂）"全部变成默认值 —— 无状态模块表现为额度算错，有状态模块则要等到消息
     * 执行时才因拿不到 actor 工厂而失败，两者都难以定位。登记由 {@link ActorTypeEntry} 的构造完成，
     * 启动路径应显式触发（见入口类的 {@code bootstrap()}），不要让登记时机取决于"谁先碰到入口类"。
     *
     * @param module  目标模块（来自 actorKey）
     * @param actorId 完整 actorId，仅用于失败时的定位信息
     */
    private ActorRuntime runtimeFor(String actorType, String actorId) {
        TypeRegistry.TypeBinding binding = registry.bindingOf(actorType);
        if (binding == null) {
            throw new IllegalStateException(
                    "actor type not registered: actorType=" + actorType + ", actorId=" + actorId
                            + "; 确认该类型的入口类已在启动时构造（ActorTypeEntry 构造即登记）");
        }
        return runtime(binding.lane());
    }

    /**
     * 登记 actorType 的 lane、mailbox 解析器与归属域解析器。
     * <p>
     * 注意顺序：类型 cap 的预算上限取决于该类型绑定的 lane，
     * 因此应先调用本方法、再调用 {@link #typePermit(String, int)}（{@link ActorTypeEntry} 已按此顺序实现）。
     * <p>
     * 一个 actorType <b>只允许一个入口类</b>：已绑定到其它入口类时直接抛异常。
     * {@link StatefulActorTypeEntry} 的注入类型安全正是建立在「同一类型只有一个入口类」之上；
     * 同一入口类重复登记（多个实例 / 启动期显式 bootstrap）是允许的，语义相同。
     *
     * @param actorType     actor 类型名
     * @param lane          该类型绑定的执行资源池
     * @param resolver      该类型的 mailbox 创建参数解析器
     * @param scopeResolver 该类型的归属域解析器（创建邮箱时调用一次）
     * @param entryType     入口类（{@code ActorTypeEntry} 的实现类，必须是具名类）
     * @throws IllegalArgumentException 任一参数为空/空白
     * @throws IllegalStateException    类型已绑定到其它入口类
     */
    public void registerType(String actorType, ActorLane lane, ActorMailboxConfigResolver resolver,
                             java.util.function.Function<ActorKey, com.zyd.game.actor.pool.ActorScope> scopeResolver,
                             Class<?> entryType) {
        registry.registerType(actorType, lane, resolver, scopeResolver, entryType, this::requireNoOrphanMailboxes);
    }

    /**
     * 注销模块绑定并<b>摘除该模块的全部邮箱</b>。我要求两件事一起做，否则会给人"已经卸载"的错觉。
     * <p>
     * 三件事必须一起做，缺一不可（否则会给人"已经卸载"的错觉）：
     * <ol>
     *   <li><b>先移除绑定</b>：此刻起该 module 的新提交会在 {@code runtimeFor} 处以
     *       "module not registered" 立即失败 —— 这是卸载能收敛的前提（存量队列只会变空）；</li>
     *   <li><b>再摘除邮箱</b>：走 runtime 的 {@code removeMailboxesOfModule}（含 passivation、等待、超时）；
     *       若只做第 1 步，存量邮箱仍会继续跑业务代码、也不会被回收；</li>
     *   <li><b>最后回收并发许可</b>：避免模块表里留下无用条目（许可本身随邮箱执行结束自然归还）。</li>
     * </ol>
     * 语义务必注意：<b>卸载会丢弃该模块所有未持久化的 actor 状态</b>，只有 passivation 成功落库的部分得以保留；
     * passivation 失败的邮箱不会被摘除（保留 + 告警），但模块已经注销，后续无法再通过入口访问它。
     * 因此"卸载"只适合确定要下线该玩法的场景，不适合当"重置缓存"用。
     *
     * @param module    模块名
     * @param entryType 当前绑定的入口类（防止"别的入口类把别人的模块注销掉"）
     * @return 被摘除的邮箱数量
     * @throws IllegalStateException 该 module 未登记，或当前绑定的不是 {@code entryType}
     */
    public int unregisterType(String actorType, Class<?> entryType) {
        ActorLane lane = registry.unregisterType(actorType, entryType);
        int removed = lane == null ? 0 : removeTypeMailboxes(actorType, lane);
        registry.releaseTypeCap(actorType);
        return removed;
    }

    /**
     * 释放某个模块的额度登记。我要求把额度还给该档位的预算，否则反复重绑会把预算吃光。
     * <p>
     * 为什么必须还：额度预算是"同一档位 Σ(额度) &lt;= 窗口"，登记只增不减的话，
     * 反复注销/重绑同一模块会把预算吃光，最后连它自己都注册不回来
     * （表现是"重启后能起、热重载后起不来"）。所以注销路径与用例清理都走这里。
     * <p>
     * 只摘除登记，<b>不动</b>已经在跑的邮箱：那些邮箱仍持有自己的许可对象，
     * 收尾时归还到旧对象上 —— 这与 {@code unregisterType} 的语义一致（先摘登记，再处理存量邮箱）。
     * 实现见 {@link TypeRegistry#releaseModulePermit(String)}。
     */
    void releaseTypeCap(String actorType) {
        registry.releaseTypeCap(actorType);
    }

    /**
     * 摘除该类型的存量邮箱。允许 runtime 尚未创建或已关闭 —— 那两种情况都说明没有存量邮箱。
     */
    private int removeTypeMailboxes(String actorType, ActorLane lane) {
        ActorRuntime runtime = runtimes.get(lane);
        if (runtime == null || runtime.isShutdown()) {
            return 0;
        }
        return runtime.removeMailboxesOfModule(actorType, ActorRuntimeDefaults.GRACEFUL_SHUTDOWN_TIMEOUT_MS);
    }

    /**
     * 类型注销/重绑的守卫（D2）：注销过的类型若在目标 lane 还留有邮箱，<b>禁止重新绑定</b>，
     * 直到业务显式调用 {@link #discardModuleMailboxes(String)}。
     * <p>
     * 为什么要禁止：actorId = {@code actorType:variant:id}，新周期提交同一 actorId 会
     * <b>命中上一个周期遗留的邮箱</b>，于是新玩法直接拿到旧 actor 实例与旧状态
     * （跨周期状态串味，比重启进程更难排查）。
     *
     * @throws IllegalStateException 类型有遗留邮箱
     */
    private void requireNoOrphanMailboxes(String actorType, ActorLane lane) {
        ActorRuntime runtime = runtimes.get(lane);
        if (runtime == null || runtime.isShutdown()) {
            return;
        }
        int orphans = runtime.countMailboxesOfModule(actorType);
        if (orphans <= 0) {
            return;
        }
        throw new IllegalStateException(
                "actor type has orphan mailboxes from previous lifecycle: actorType=" + actorType
                        + ", orphanCount=" + orphans
                        + ", sample=" + runtime.sampleMailboxIdsOfModule(actorType, 3)
                        + "; 这些邮箱持有上一周期的 actor 状态（通常是卸载时 passivation 失败留下的）。"
                        + "请先让落库恢复后重新卸载，或显式调用 ActorManager#discardModuleMailboxes(actorType) 丢弃它们");
    }

    /**
     * 显式丢弃某个 module 的遗留邮箱（<b>危险动作</b>）。我把它做成显式调用：未落库的状态会随之丢失，不能由框架替业务决定。
     * <p>
     * 只用于"遗留邮箱挡住了重新绑定、而业务确认这些状态可以不要"的场景。两条护栏：
     * <ul>
     *   <li><b>只允许对已注销的 module 调用</b>：module 仍在绑定中时直接抛异常 ——
     *       否则一次误调用会把活跃 actor 的状态（刚产生的增量）直接丢掉；</li>
     *   <li>丢弃仍要求邮箱当前不被占用（不打断正在执行的消息），因此可能部分成功：
     *       返回值是实际丢弃数量，未成功的稍后可再调一次。</li>
     * </ul>
     *
     * @param module 已注销的模块名
     * @return 实际丢弃的邮箱数量
     * @throws IllegalStateException module 仍在绑定中
     */
    int discardModuleMailboxes(String module) {
        if (module == null || module.isBlank()) {
            throw new IllegalArgumentException("module must not be blank");
        }
        if (registry.isBound(module)) {
            throw new IllegalStateException(
                    "refuse to discard mailboxes of a bound module: module=" + module
                            + "; 该 module 仍在服务中，丢弃会直接丢掉活跃 actor 的状态。"
                            + "请先 unregisterType（或 shutdownType）再丢弃");
        }
        int discarded = 0;
        for (ActorRuntime runtime : runtimes.values()) {
            if (!runtime.isShutdown()) {
                discarded += runtime.discardMailboxesOfModule(module);
            }
        }
        if (discarded > 0) {
            ActorLog.defaultLog.warn(
                    "<ActorManager> discarded orphan mailboxes of module, module={}, count={}", module, discarded);
        }
        return discarded;
    }

    /**
     * 已登记模块的只读名字集合。我保证它只读、不创建任何东西 —— 观测路径不该有副作用。
     * <p>
     * 用途：和 {@code ActorRuntimeConfig.modulePermitOverrides()} 的键做差集，
     * 找出"配置了 {@code <Module>} 但没有任何模块登记"的名字 —— 那些覆盖永远不会生效，
     * 而过去的表现是<b>静默回退到 Common 默认值</b>，只有对着启动日志逐条比对才能发现。
     */
    Set<String> registeredTypes() {
        return registry.registeredTypes();
    }

    /**
     * 采集所有已创建档位的运行态快照。我只遍历已创建的档位，不顺手把它们拉起来。
     */
    public List<ActorRuntimeStats> stats() {
        List<ActorRuntimeStats> result = new ArrayList<>(runtimes.size());
        for (ActorRuntime runtime : runtimes.values()) {
            result.add(runtime.stats());
        }
        return result;
    }

    /**
     * 采集所有已注册模块的并发额度快照。我按已注册模块逐条给，读的人不必对着配置拼。
     * <p>
     * 只读 {@code Semaphore.availablePermits()}，不加锁、不改状态：这个方法是给监控与压测报告用的，
     * 它必须能在热路径之外被高频调用而不影响被测系统。
     * <p>
     * 模块所属档位从 {@link TypeRegistry} 取（额度的预算上限就是这个档位的窗口）；
     * 绑定已被反注册（模块下线）时不返回 —— 那说明该额度已经不再生效，报出来只会误导。
     */
    public List<TypePermitStats> typePermitStats() {
        List<TypeRegistry.PermitEntry> entries = registry.permitEntries();
        List<TypePermitStats> result = new ArrayList<>(entries.size());
        for (TypeRegistry.PermitEntry entry : entries) {
            TypePermitGate permit = entry.permit();
            int max = permit.maxConcurrentTasks();
            int inFlight = permit.inFlight();
            int peakInFlight = permit.peakInFlight();
            int usagePercent = max <= 0 ? 0 : (int) Math.round(inFlight * 100.0d / max);
            // 被 cap 挡回去的次数按 actorType 从 runtime 取：它是「cap 不够」最精确的信号。
            // 刻意用 runtimes.get(...) 而不是 runtime(...)：后者会<b>创建</b> runtime，
            // 而这是只读的观测路径，观测不该有副作用（会凭空多出一个 dispatcher 线程）。
            ActorRuntime bound = runtimes.get(entry.lane());
            long denied = bound == null ? 0L : bound.modulePermitDenied(entry.actorType());
            result.add(new TypePermitStats(entry.actorType(), entry.lane(), max, entry.source(), inFlight,
                    peakInFlight, usagePercent, denied));
        }
        return result;
    }

    /**
     * 清零所有模块的区间峰值。我让 {@link TypePermitReporter} 每次上报后调它，好让"本周期峰值"有意义。
     * <p>
     * 为什么由上报方主动清零，而不是让采集方自己算"上次上报以来的峰值"：上报是唯一知道
     * "一个区间有多长"的地方（周期可配），把区间边界交给它，峰值语义才能和
     * {@code denied} 的"本周期增量"对齐 —— 两行数字出自同一个区间，读的人才能放在一起比。
     * <p>
     * 只清峰值，<b>不动</b> {@code denied} 与许可本身：后者是累计计数器与并发控制，
     * 清掉会破坏语义（累计计数被清零后就再也答不出"这个模块总共被挡过多少次"）。
     */
    void resetModulePermitPeaks() {
        registry.resetTypePermitPeaks();
    }

    /**
     * 取某个 module 的共享并发许可。我按 module 全进程共享：多个入口不会各拿一份额度。
     * <p>
     * 同一 module 只会创建一个许可池：多个入口注册同一 module 时共享同一额度，
     * 后注册者不会覆盖前者（额度不同时保留首次值并打印告警）。
     * <p>
     * <b>额度逐字生效</b>（2026-09-21 改）：{@code maxConcurrentTasks} 就是生效值，
     * 不再被窗口按分母收敛。取而代之的是一条<b>显式的预算校验</b>：
     * 同一档位上 {@code Σ(各模块额度) <= 窗口}，不满足就<b>直接抛异常</b>。
     * <p>
     * <b>为什么这样改（原来用 {@code moduleWindowDivisor} 收敛）</b>：
     * 旧做法的目的是"防止单个模块占满整个窗口"，但实现方式是<b>静默改写一个显式配置的数字</b>
     * （你写 128、系统给你 64，只留一行 warn），带来四个问题：
     * <ul>
     *   <li>生效额度依赖<b>机器核数</b>（窗口 = 核数 × 倍数），同一份 XML 换台机器就变了；</li>
     *   <li>"至少还能并行一个同规模模块"这个保证只在<b>恰好 2 个模块</b>时成立，
     *       加第 3 个模块后 {@code 2 × 窗口/2 = 窗口}，第 3 个照样饿死且无任何提示；</li>
     *   <li>分母是 {@code Common} 级（全局）的，而正确取值是"按该档位有几个模块"定的
     *       —— 主服 SWORN 有 2 个模块、跨服只有 1 个，一个常量不可能同时对；</li>
     *   <li>它与自动窗口的下界（{@code 核数 × 32}）叠乘，会让 {@code windowFactor} 变成
     *       一个"怎么配都不生效"的旋钮（12 核时上限恒 ≥ 192 &gt; 128）。</li>
     * </ul>
     * 改成"预算校验"后：额度逐字生效、不依赖核数、不假设模块数、
     * 配错在<b>启动期直接失败并列出逐模块清单</b>，而不是静默钳制。
     * <p>
     * <b>这条校验如何保证"没有模块能饿死别人"</b>：派发时一个邮箱持有
     * 恰好 1 个模块许可 + 1 个窗口许可（自续跑只做容量探测，不额外占许可）。
     * 于是当模块 B 有消息要跑时，其它模块最多占 {@code Σ_{m≠B} 额度_m}
     * {@code <= 窗口 - 额度_B} 个窗口许可，<b>至少还剩 额度_B 个给 B</b> —— B 立即拿到，
     * 不必等任何人的时间片结束。该保证只依赖"Σ ≤ 窗口"，与模块数量、核数都无关。
     *
     * @param maxConcurrentTasks 期望的并发额度，必须 &gt;= 1；<b>该值会逐字生效</b>。
     * @throws IllegalArgumentException {@code maxConcurrentTasks <= 0} 时抛出：额度为 0 会让该模块所有消息
     *                                  永久阻塞，并持续占用 runtime 并发许可，必须直接拒绝而不是默认成 1。
     * @throws IllegalStateException    额度超过窗口，或该档位 {@code Σ(额度) > 窗口} 时抛出。
     *                                  这两种配置都无法满足"模块之间互不饿死"，必须在启动期暴露。
     */
    public TypePermitGate typePermit(String actorType, int cap) {
        // 实现见 TypeRegistry#typePermit：那里持有锁与「Σcap <= lane 窗口」的校验。
        // 窗口由本类提供（与 runtime 实际使用的窗口同源），避免两处各算一遍而漂移。
        return registry.typePermit(actorType, cap, "code", this::windowOf, null);
    }

    /**
     * 同 {@link #typePermit(String, int)}，并登记该模块的<b>自动扩容策略供给器</b>。
     * <p>
     * 传供给器而不是策略值：模块入口在构造器里登记，那一刻子类字段还没初始化，
     * 直接取值只能拿到"未初始化"的答案；真正取值推迟到扩容那一刻（见 {@code TypeRegistry}）。
     *
     * @param expansionPolicySupplier 由入口提供的策略供给器；{@code null} = 不扩容
     */
    public TypePermitGate typePermit(
            String actorType,
            int cap,
            Supplier<ActorPermitExpansionPolicy> expansionPolicySupplier
    ) {
        return typePermit(actorType, cap, "code", expansionPolicySupplier);
    }

    /** 同 {@link #typePermit(String, int, Supplier)}，并记录实际 cap 来源。 */
    public TypePermitGate typePermit(
            String actorType,
            int cap,
            String source,
            Supplier<ActorPermitExpansionPolicy> expansionPolicySupplier
    ) {
        return registry.typePermit(actorType, cap, source, this::windowOf, expansionPolicySupplier);
    }

    /**
     * 按观测到的拒绝次数给某模块扩一步额度（供 {@code TypePermitReporter} 调用）。
     * <p>
     * 判据、上限与"Σ额度 <= 窗口"的夹取都在 {@code TypeRegistry#tryExpandPermit} 里，
     * 本方法只负责把窗口口径传下去 —— 与登记校验共用同一个 {@link #windowOf}。
     *
     * @return 真的扩了返回事件；策略关闭 / 已到上限 / 窗口无余量时返回 {@code null}
     */
    ActorPermitExpansion tryExpandLaneWindow(ActorLane lane, ActorPermitExpansionPolicy policy, long deniedInWindow) {
        if (policy == null || !policy.enabled() || lane == null) {
            return null;
        }
        ActorRuntime runtime = runtimes.get(lane);
        if (runtime == null || runtime.isShutdown()) {
            return null;
        }
        int current = runtime.windowSize();
        int configured = ActorRuntimeConfig.getInstance().laneWindow(lane);
        int windowMax = Math.max(current, configured * 4);
        int target = Math.min(policy.nextPermit(current), windowMax);
        if (target <= current || !runtime.expandWindowTo(target)) {
            return null;
        }
        return new ActorPermitExpansion(lane, current, target, deniedInWindow, windowMax);
    }

    /**
     * 按类型触发一次 lane 窗口扩容（供 {@code TypePermitReporter} 使用）。
     * <p>
     * 扩容策略由类型声明，但作用于该类型所属的 lane 窗口；没有 cap 的类型没有策略，直接返回 {@code null}。
     */
    ActorPermitExpansion tryExpandTypePermit(String actorType, long deniedInWindow) {
        TypeRegistry.TypeBinding binding = registry.bindingOf(actorType);
        if (binding == null) {
            return null;
        }
        return tryExpandLaneWindow(binding.lane(), registry.expansionPolicyOf(actorType), deniedInWindow);
    }

    /**
     * 该 lane runtime 的窗口大小。它就是类型 cap 的预算上限，所以要与工厂用同一个口径算。
     * <p>
     * 与 {@link ActorRuntimeFactory#resolveWindow} 同源，保证"校验用的窗口"与
     * "runtime 实际使用的窗口"永远一致 —— 两处各算一遍必然漂移，
     * 而漂移的表现是"校验说没超、运行时却不够用"。
     */
    private int windowOf(ActorLane lane) {
        return ActorRuntimeConfig.getInstance().laneWindow(lane);
    }

    /**
     * mailbox 参数解析入口。我按 actorId 的 module 找注册的解析器，未注册时退回默认配置而不是失败。
     * <p>
     * 实现见 {@link TypeRegistry#resolveMailboxConfig(String)} —— 解析器登记在模块表里，
     * 让本类只剩"路由 + 转发"。
     */
    private ActorMailboxConfig resolveMailboxConfig(String actorId) {
        return registry.resolveMailboxConfig(actorId);
    }

    /**
     * 归属域解析入口。创建邮箱时调用一次，结果登记进 runtime 的 scope 索引。
     */
    private com.zyd.game.actor.pool.ActorScope resolveScope(String actorId) {
        return registry.resolveScope(actorId);
    }

    /**
     * 按结构化 key 取目标 runtime。<b>编码只算一次</b>：它原来是
     * {@code runtimeFor(key.actorType(), key.encode()).submit(key.encode(), ...)} —— 同一次提交里
     * 编码两次（每次都是一次 {@code long→String} 加两次拼接）。现在由调用方算一次再复用，
     * 既少一半分配，也让"路由用的 id"与"入队用的 id"在代码上<b>一眼可见是同一个</b>。
     */
    private ActorRuntime runtimeFor(ActorKey actorKey) {
        return runtimeFor(actorKey.actorType(), actorKey.encode());
    }

    /**
     * 提交无返回值任务（结构化 key 版，供 {@link ActorTypeEntry} 使用）。我把这一层留成门面：业务不该直接碰 runtime。
     */
    public void submit(
            ActorKey actorKey,
            Runnable action,
            ActorShutdownDisposition shutdownDisposition
    ) {
        runtimeFor(actorKey).submit(actorKey.encode(), action, shutdownDisposition);
    }

    /**
     * 提交无返回值任务，<b>邮箱满时按 {@code retry} 有界重试</b>。
     * <p>
     * 只对「邮箱满」重试（实现里认 {@link MailboxFullException}）：runtime 已关闭、邮箱持续被回收
     * 这两种拒绝换新邮箱或再等也没用，必须立刻把异常交给调用方。
     * <p>
     * 重试在<b>调用方线程</b>上 {@code parkNanos}，等待上界见 {@link ActorSubmitRetry}。
     * 中断会提前结束重试（抛出原异常，中断标志保留），不会被 parkNanos 吞掉。
     *
     * @param retry 重试策略；{@link ActorSubmitRetry#NONE} 与 3 参版本逐字等价
     */
    public void submit(
            ActorKey actorKey,
            Runnable action,
            ActorShutdownDisposition shutdownDisposition,
            ActorSubmitRetry retry
    ) {
        Objects.requireNonNull(retry, "retry must not be null");
        if (!retry.enabled()) {
            submit(actorKey, action, shutdownDisposition);
            return;
        }
        submitWithRetry(retry, () -> submit(actorKey, action, shutdownDisposition));
    }

    /**
     * 提交有返回值消息（结构化 key 版）。我让返回的 future 由消息体执行完成后兑现，调用方不必轮询。
     */
    public <T> CompletableFuture<T> submit(
            ActorKey actorKey,
            Supplier<T> action,
            ActorShutdownDisposition shutdownDisposition
    ) {
        return runtimeFor(actorKey).submit(actorKey.encode(), action, shutdownDisposition);
    }

    /**
     * 提交无返回值任务（结构化 key 版，供 {@link ActorTypeEntry} 使用）。我要求 key 的 type 段与入口声明一致。
     */
    public void submit(ActorKey actorKey, ActorTask task) {
        runtimeFor(actorKey).submit(actorKey.encode(), task);
    }

    /**
     * 提交操作型消息（有状态 actor）。我让框架注入 actor 实例，业务只写"做什么"。
     */
    public void submitActorAction(
            ActorKey actorKey,
            ActorAction<ManagedActor> action,
            ActorShutdownDisposition shutdownDisposition
    ) {
        runtimeFor(actorKey).submitAction(actorKey.encode(), action, shutdownDisposition);
    }

    /**
     * 提交操作型消息，<b>邮箱满时按 {@code retry} 有界重试</b>（有状态 actor 的对应重载）。
     *
     * @see #submit(ActorKey, Runnable, ActorShutdownDisposition, ActorSubmitRetry)
     */
    public void submitActorAction(
            ActorKey actorKey,
            ActorAction<ManagedActor> action,
            ActorShutdownDisposition shutdownDisposition,
            ActorSubmitRetry retry
    ) {
        Objects.requireNonNull(retry, "retry must not be null");
        if (!retry.enabled()) {
            submitActorAction(actorKey, action, shutdownDisposition);
            return;
        }
        submitWithRetry(retry, () -> submitActorAction(actorKey, action, shutdownDisposition));
    }

    /**
     * 有界重试的唯一实现入口。我把循环放在 {@link SubmitRetryLoop} 里而不是写在这里：
     * 循环的判据（重试几次、等多久、遇中断怎么办）必须能被用例直接钉住，
     * 而经"真实 runtime + 真满队列"去验证既慢又依赖调度时序。
     */
    private static void submitWithRetry(ActorSubmitRetry retry, Runnable attempt) {
        SubmitRetryLoop.run(retry, attempt);
    }

    /**
     * 提交查询型消息（有状态 actor）。我要求查询结果不可变，避免状态逃逸。
     */
    public <R> CompletableFuture<R> submitActorQuery(
            ActorKey actorKey,
            ActorQuery<ManagedActor, R> query,
            ActorShutdownDisposition shutdownDisposition
    ) {
        return runtimeFor(actorKey).submitQuery(actorKey.encode(), query, shutdownDisposition);
    }

    /**
     * 提交有返回值消息（结构化 key 版，供 {@link ActorTypeEntry} 使用）。我按 module 路由，调用方不必指定档位。
     */
    public <T> CompletableFuture<T> submit(ActorKey actorKey, ActorMessage<T> message) {
        return runtimeFor(actorKey).submit(actorKey.encode(), message);
    }

    /**
     * 提交无返回值任务（原始 actorId 版）。我把它限定在包内使用：业务请走 {@link ActorTypeEntry}。
     */
    public void submit(String actorId, ActorTask task) {
        runtimeFor(actorTypeOf(actorId), actorId).submit(actorId, task);
    }

    /**
     * 提交无返回值任务（原始 actorId 版 + 显式关闭语义）。
     */
    public void submit(
            String actorId,
            Runnable action,
            ActorShutdownDisposition shutdownDisposition
    ) {
        runtimeFor(actorTypeOf(actorId), actorId).submit(actorId, action, shutdownDisposition);
    }

    /**
     * 提交有返回值消息（原始 actorId 版 + 显式关闭语义）。
     */
    public <T> CompletableFuture<T> submit(
            String actorId,
            Supplier<T> action,
            ActorShutdownDisposition shutdownDisposition
    ) {
        return runtimeFor(actorTypeOf(actorId), actorId).submit(actorId, action, shutdownDisposition);
    }

    /**
     * 提交有返回值消息（原始 actorId 版，<b>包内使用</b>）。理由同上：业务应走入口类。
     */
    public <T> CompletableFuture<T> submit(String actorId, ActorMessage<T> message) {
        return runtimeFor(actorTypeOf(actorId), actorId).submit(actorId, message);
    }

    /**
     * 启动后校验：配置里每条 {@code <Type name>} 都必须对应一个已登记的类型。
     * <p>
     * 只应在启动完成、所有入口类都登记之后调用一次。存在未匹配项时抛异常
     * （配置项没有对应实体，一定是笔误或代码删了没清配置）。
     */
    public List<String> requireConfiguredTypesRegistered() {
        return registry.requireConfiguredTypesRegistered();
    }

    /**
     * 各 lane 的归属域索引摘要（scope 数、actor 数、top 5）。只读、无副作用。
     */
    public String scopeSummary() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<ActorLane, ActorRuntime> entry : runtimes.entrySet()) {
            if (sb.length() > 0) {
                sb.append(" | ");
            }
            sb.append(entry.getKey()).append(": ").append(entry.getValue().scopeIndex().describe());
        }
        return sb.toString();
    }

    /**
     * 关闭某个归属域下的全部 actor。
     * <p>
     * 语义（顺序不可调换）：
     * <ol>
     *   <li>先把该 scope 标记为 closing —— 之后创建该 scope 的 actor 会被拒绝（防复活）；</li>
     *   <li>向每个 actor 投递一条排空消息（按 FIFO 把已入队消息跑完）；</li>
     *   <li>摘除邮箱（含 passivation 与等待）；</li>
     *   <li>清除 closing 标记。</li>
     * </ol>
     * <p>
     * <b>失败语义</b>：超时的 actor 不摘除，返回已摘除数量并记 WARN；调用方（排空协调器）
     * 决定是否继续。<b>绝不静默返回「成功」</b>。
     * <p>
     * <b>顺序铁律</b>：调用方必须先在刷库（FLUSHED）之后调本方法 —— actor 关闭后刷库拿不到内存状态，
     * 等于丢数据。
     *
     * @param scope       归属域
     * @param disposition 关闭时残留消息的处理方式
     * @param timeoutMs   等待每个 actor 完成排空的上限
     * @return 实际摘除的 actor 数量
     */
    public CompletableFuture<Integer> closeScope(ActorScope scope,
                                                 ActorShutdownDisposition disposition,
                                                 long timeoutMs) {
        Objects.requireNonNull(scope, "scope must not be null");
        ActorShutdownDisposition effective = disposition == null
                ? ActorShutdownDisposition.MUST_CONSUME : disposition;
        return CompletableFuture.supplyAsync(() -> {
            for (ActorRuntime runtime : runtimes.values()) {
                runtime.scopeIndex().markClosing(scope);
            }
            try {
                long startNanos = System.nanoTime();
                long deadline = startNanos + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, timeoutMs));
                int total = 0;
                int removed = 0;
                for (ActorRuntime runtime : runtimes.values()) {
                    Set<String> actorIds = runtime.scopeIndex().snapshot(scope);
                    if (actorIds.isEmpty()) {
                        continue;
                    }
                    total += actorIds.size();
                    // 投递一条排空消息：FIFO 保证它之前的消息先跑完，之后摘除才不丢消息。
                    for (String actorId : actorIds) {
                        try {
                            runtime.submit(actorId, () -> { }, effective);
                        } catch (RuntimeException ignored) {
                            // 邮箱满 / 已关闭：摘除路径会处理，这里不阻断其它 actor。
                        }
                    }
                    long remainingMs = Math.max(0L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                    removed += runtime.removeMailboxesOfIds(actorIds, remainingMs);
                }
                int timedOut = total - removed;
                if (timedOut > 0) {
                    ActorLog.defaultLog.warn(
                            "<ActorManager> closeScope incomplete, scope={}, requested={}, removed={}, timedOut={}",
                            scope, total, removed, timedOut);
                } else {
                    ActorLog.defaultLog.info(
                            "<ActorManager> closeScope done, scope={}, requested={}, removed={}, costMs={}",
                            scope, total, removed, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos));
                }
                return removed;
            } finally {
                for (ActorRuntime runtime : runtimes.values()) {
                    runtime.scopeIndex().clearClosing(scope);
                }
            }
        });
    }

    /**
     * 清除 closing 标记，允许该 scope 重新创建 actor（切回本机时调用）。
     */
    public void openScope(ActorScope scope) {
        if (scope == null) {
            return;
        }
        for (ActorRuntime runtime : runtimes.values()) {
            runtime.scopeIndex().clearClosing(scope);
        }
    }

    /**
     * 关闭所有已创建的 runtime。每个 runtime 自己保证「只关一次」。
     */
    public void shutdown() {
        for (ActorRuntime runtime : runtimes.values()) {
            runtime.close();
        }
    }

    /**
     * 全局单例承载区。我把单例放这里，避免与实例字段混排。
     */
    private static final class SharedManager {
        /**
         * 全局默认 ActorManager 单例。我留它给通用业务直接接入，不必自己持有实例。
         */
        private static final ActorManager INSTANCE = new ActorManager();
    }
}
