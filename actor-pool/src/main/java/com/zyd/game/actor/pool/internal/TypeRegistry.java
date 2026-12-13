package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorLane;
import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorMailboxConfig;
import com.zyd.game.actor.pool.ActorMailboxConfigResolver;
import com.zyd.game.actor.pool.ActorPermitExpansionPolicy;
import com.zyd.game.actor.pool.ActorRuntimeConfig;
import com.zyd.game.actor.pool.ActorScope;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * <b>ActorType 登记表 + 类型 cap 表</b>（包内可见，只给框架自己用）。
 *
 * <h2>它保护的不变量（改这里之前必读）</h2>
 * <ul>
 *   <li><b>一个 actorType 只能绑一个入口类</b>：{@link #registerType} 用 {@code entryType} 身份比较；
 *       违反的后果是 actor 工厂被静默换掉，{@code StatefulActorTypeEntry} 的注入类型不再可信；</li>
 *   <li><b>同一 lane 内 Σ(显式 cap) ≤ 该 lane 的窗口</b>：{@link #typePermit} 在同一把锁内完成
 *       「读全量 + 求和 + 校验 + 写入」；换成 {@code ConcurrentHashMap.compute} 只锁一个桶，
 *       两个不同类型并发登记会双双通过校验（这正是要防的情况）；</li>
 *   <li><b>注销过的 actorType 重新绑定前必须没有遗留邮箱</b>：否则新周期会命中旧 actor 实例
 *       （跨周期状态串味）。判定要问 runtime，所以通过 {@link OrphanGuard} 回调出去 ——
 *       本类不认识 {@link ActorRuntime}。</li>
 * </ul>
 *
 * <h2>cap 的口径（2026-12-09 改）</h2>
 * 没有声明 cap 的类型<b>不参与求和</b>，共享 lane 的剩余窗口 —— 这就是「新增类型零配置」的机制保证。
 * 只有显式声明了 cap 的热点类型才会创建 {@link TypePermitGate}。
 *
 * <h2>并发约定</h2>
 * 两张表是 {@code ConcurrentHashMap}（读路径无锁）；只有<b>写</b>（登记、注销、发 cap、释放 cap）
 * 走 {@link #capRegistrationLock}。派发与执行路径只读已建好的 {@link TypePermitGate}。
 *
 * <h2>依赖方向</h2>
 * 本类<b>不认识</b> {@code ActorRuntime}、也不认识 dispatcher / 回收器 / 观测面。
 * 需要 runtime 侧信息的两处（遗留邮箱守卫、{@code denied} 计数）都由调用方以回调/参数给出。
 */
final class TypeRegistry {

    /**
     * 一个 actorType 的绑定信息：lane、mailbox 参数解析器、归属域解析器、入口类。
     *
     * @param lane          该类型跟谁共享窗口
     * @param resolver      该类型的 mailbox 创建参数解析器
     * @param scopeResolver 该类型的归属域解析器（创建邮箱时调用一次；返回 null 表示不参与）
     * @param entryType     绑定该 actorType 的入口类（阻止同名类型被另一个入口静默接管）
     */
    record TypeBinding(
            ActorLane lane,
            ActorMailboxConfigResolver resolver,
            Function<ActorKey, ActorScope> scopeResolver,
            Class<?> entryType
    ) {
    }

    /**
     * 遗留邮箱守卫：注销过的 actorType 重新绑定时，若目标 lane 仍留着该类型的邮箱，必须<b>抛异常</b>。
     * <p>
     * 做成回调而不是让本类去问 runtime：登记表不该认识运行时。
     */
    @FunctionalInterface
    interface OrphanGuard {
        void requireNoOrphanMailboxes(String actorType, ActorLane lane);
    }

    /**
     * 按 lane 取窗口。由调用方提供，保证「校验用的窗口」与「runtime 实际使用的窗口」同源 ——
     * 两处各算一遍必然漂移，而漂移的表现是「校验说没超、运行时却不够用」。
     */
    @FunctionalInterface
    interface WindowResolver {
        int windowOf(ActorLane lane);
    }

    /** actorType → lane 与解析器绑定。按类型名路由，提交方不必携带 lane 参数。 */
    private final Map<String, TypeBinding> typeBindings = new ConcurrentHashMap<>();

    /**
     * actorType → 类型级 cap 许可（峰值也放在许可里）。
     * <p>
     * cap 与登记时所属的 <b>lane</b> 一起存（{@link RegisteredCap}），而不是只在
     * {@code typeBindings} 里记 lane：注销流程会先删绑定、再等存量邮箱摘除（最长 15 秒），
     * 最后才 {@link #releaseTypeCap}。若预算校验靠「查绑定」反推 lane，那 15 秒里
     * 正在卸载的类型会因找不到绑定而被错算进别的 lane，可能误拒新类型登记。
     */
    private final Map<String, RegisteredCap> typeCaps = new ConcurrentHashMap<>();

    /** 被注销过的 actorType：重绑时校验遗留邮箱。 */
    private final Set<String> retiredTypes = ConcurrentHashMap.newKeySet();

    /**
     * 一条已发放的类型 cap：登记时的 lane + 许可本体 + 该类型声明的扩容策略。
     * <p>
     * 扩容策略存的是<b>供给器</b>而不是值：入口在构造器里登记，那一刻子类字段还没初始化，
     * 若当时就去问 {@code typePermitExpansionPolicy()}，拿到的一定是「未初始化」的答案。
     */
    private record RegisteredCap(
            ActorLane lane,
            TypePermitGate gate,
            String source,
            Supplier<ActorPermitExpansionPolicy> expansionPolicySupplier
    ) {
        ActorPermitExpansionPolicy expansionPolicy() {
            ActorPermitExpansionPolicy policy = expansionPolicySupplier == null ? null : expansionPolicySupplier.get();
            return policy == null ? ActorPermitExpansionPolicy.none() : policy;
        }
    }

    /**
     * 类型 cap 登记的互斥锁（显式 {@link ReentrantLock}，仓库约定禁用 {@code synchronized}）。
     * <p>
     * <b>它保护的不变量</b>：同一 lane 上 {@code Σ(各类型 cap) <= 窗口}。
     * <p>
     * 为什么必须有这把锁：cap 登记的「读全量 + 校验 + 写入」是复合操作，而
     * {@code ConcurrentHashMap.compute} 只锁<b>一个桶</b> —— 两个不同类型（不同桶）并发登记时，
     * 各自的求和都看不到对方，于是双双通过校验，结果 Σ 超出窗口而没有任何人报错。
     * <p>
     * 与哪条路径互斥：只与其它类型登记/注销互斥（启动期为主）。<b>不与任何热路径互斥</b> ——
     * 派发/执行路径只读已经建好的 {@link TypePermitGate}。
     */
    private final ReentrantLock capRegistrationLock = new ReentrantLock();

    /**
     * 登记 actorType 的 lane 与解析器。
     * <p>
     * 注意顺序：cap 的预算上限取决于该类型绑定的 lane，因此应先调用本方法、再调用
     * {@link #typePermit}（入口类已按此顺序实现）。
     * <p>
     * <b>为什么全程持锁</b>：本方法的「查是否存在 → 校验入口类 → 写绑定」是复合操作。
     * 释放锁后两个不同入口类并发登记同一类型，可能双双通过 {@code existing == null} 检查，
     * 后写者静默覆盖前者 —— 而这正是「一个 actorType 只能有一个入口类」要防的情况。
     *
     * @throws IllegalArgumentException 任一参数为空/空白
     * @throws IllegalStateException    类型已绑定到其它入口类，或有上一周期的遗留邮箱
     */
    void registerType(String actorType, ActorLane lane, ActorMailboxConfigResolver resolver,
                      Function<ActorKey, ActorScope> scopeResolver, Class<?> entryType, OrphanGuard orphanGuard) {
        if (actorType == null || actorType.isBlank() || lane == null || resolver == null
                || scopeResolver == null || entryType == null) {
            throw new IllegalArgumentException(
                    "registerType requires non-blank actorType and non-null lane/resolver/scopeResolver/entryType, "
                            + "actorType=" + actorType);
        }
        capRegistrationLock.lock();
        try {
            TypeBinding existing = typeBindings.get(actorType);
            if (existing != null && existing.entryType() != entryType) {
                throw new IllegalStateException(
                        "actor type already bound to another entry class: actorType=" + actorType
                                + ", boundEntry=" + existing.entryType().getName()
                                + ", newEntry=" + entryType.getName()
                                + "; 一个 actorType 只能有一个入口类（否则 actor 工厂会被覆盖，注入实例类型不再可信）");
            }
            if (existing != null && existing.lane() != lane) {
                throw new IllegalStateException(
                        "actor type already bound to another lane: actorType=" + actorType
                                + ", boundLane=" + existing.lane() + ", newLane=" + lane
                                + "; lane 由入口类声明，同一类型不能同时属于两个 lane");
            }
            if (retiredTypes.contains(actorType)) {
                // 注销过的类型再次绑定时，要求没有遗留邮箱：否则新周期会复用旧 actor 实例（跨周期状态串味）。
                orphanGuard.requireNoOrphanMailboxes(actorType, lane);
                retiredTypes.remove(actorType);
            }
            typeBindings.put(actorType, new TypeBinding(lane, resolver, scopeResolver, entryType));
        } finally {
            capRegistrationLock.unlock();
        }
    }

    /**
     * 移除类型绑定并返回它绑定的 lane。
     * <p>
     * 与 {@link #registerType} 用同一把锁串行化：否则「注销」与「另一个入口类登记同一类型」并发时，
     * 可能出现「注销校验通过 → 登记写入新绑定 → 注销删掉新绑定」的交叉，把一次成功的登记悄悄抹掉。
     *
     * @throws IllegalArgumentException 参数为空/空白
     * @throws IllegalStateException    类型未登记，或当前绑定的不是 {@code entryType}
     */
    ActorLane unregisterType(String actorType, Class<?> entryType) {
        if (actorType == null || actorType.isBlank() || entryType == null) {
            throw new IllegalArgumentException(
                    "unregisterType requires non-blank actorType and non-null entryType, actorType=" + actorType);
        }
        capRegistrationLock.lock();
        try {
            TypeBinding binding = typeBindings.get(actorType);
            if (binding == null) {
                throw new IllegalStateException("actor type not registered: actorType=" + actorType);
            }
            if (binding.entryType() != entryType) {
                throw new IllegalStateException(
                        "actor type is bound to another entry class: actorType=" + actorType
                                + ", boundEntry=" + binding.entryType().getName()
                                + ", unregisterBy=" + entryType.getName());
            }
            typeBindings.remove(actorType, binding);
            retiredTypes.add(actorType);
            return binding.lane();
        } finally {
            capRegistrationLock.unlock();
        }
    }

    /**
     * 释放某个类型的 cap 登记。把 cap 还给该 lane 的预算，否则反复重绑会把预算吃光。
     * <p>
     * 只摘除登记，<b>不动</b>已经在跑的邮箱：那些邮箱仍持有自己的许可对象，收尾时归还到旧对象上。
     */
    void releaseTypeCap(String actorType) {
        capRegistrationLock.lock();
        try {
            typeCaps.remove(actorType);
        } finally {
            capRegistrationLock.unlock();
        }
    }

    /** 该类型是否仍在绑定中（用于「拒绝丢弃活跃类型的邮箱」这条护栏）。 */
    boolean isBound(String actorType) {
        return actorType != null && typeBindings.containsKey(actorType);
    }

    /** 该类型的绑定；未登记时返回 {@code null}。 */
    TypeBinding bindingOf(String actorType) {
        return actorType == null ? null : typeBindings.get(actorType);
    }

    /** 该类型的共享 cap 许可；未声明 cap 时返回 {@code null}（表示共享 lane 窗口）。 */
    TypePermitGate permitOf(String actorType) {
        RegisteredCap registered = actorType == null ? null : typeCaps.get(actorType);
        return registered == null ? null : registered.gate();
    }

    /**
     * 该类型声明的扩容策略；没有 cap 或没声明时返回 {@link ActorPermitExpansionPolicy#none()}。
     */
    ActorPermitExpansionPolicy expansionPolicyOf(String actorType) {
        RegisteredCap registered = actorType == null ? null : typeCaps.get(actorType);
        return registered == null ? ActorPermitExpansionPolicy.none() : registered.expansionPolicy();
    }

    /**
     * 按 actorId 找该类型的 mailbox 参数解析器并求值；未登记或解析器返回 null 时用默认配置。
     * <p>
     * 未登记时<b>不抛异常</b>：这个方法在邮箱创建路径上被调用，而「未登记」此时已经被提交路径
     * 挡过一次；返回默认配置让「邮箱已建、类型刚被注销」这个竞态窗口仍然能建出邮箱
     * （随后消息会因 runtime 关闭而快速失败），比在建邮箱时抛异常更好定位。
     */
    ActorMailboxConfig resolveMailboxConfig(String actorId) {
        ActorKey actorKey = ActorKey.decode(actorId);
        if (actorKey == null) {
            return ActorMailboxConfig.DEFAULT;
        }
        TypeBinding binding = typeBindings.get(actorKey.actorType());
        if (binding == null) {
            return ActorMailboxConfig.DEFAULT;
        }
        ActorMailboxConfig config = binding.resolver().resolve(actorId);
        return config == null ? ActorMailboxConfig.DEFAULT : config;
    }

    /**
     * 按 actorId 解析归属域；未登记或解析器返回 null 时返回 {@code null}（不参与归属域）。
     * <p>
     * 只在邮箱创建时调用一次（见 {@link ActorRuntime}），之后索引与声明一致。
     */
    ActorScope resolveScope(String actorId) {
        ActorKey actorKey = ActorKey.decode(actorId);
        if (actorKey == null) {
            return null;
        }
        TypeBinding binding = typeBindings.get(actorKey.actorType());
        if (binding == null) {
            return null;
        }
        return binding.scopeResolver().apply(actorKey);
    }

    /**
     * 已登记类型的只读名字集合。只读、不创建任何东西 —— 观测路径不该有副作用。
     * <p>
     * 用途：和 {@code ActorRuntimeConfig.configuredTypes()} 做差集，找出
     * 「配了 {@code <Type>} 但没有任何类型登记」的笔误 —— 那些 cap 永远不会生效。
     */
    Set<String> registeredTypes() {
        return Set.copyOf(typeBindings.keySet());
    }

    /**
     * 取某个类型的共享 cap 许可。按类型全进程共享：多个入口不会各拿一份 cap。
     * <p>
     * 同一类型只会创建一个许可池；后注册者不会覆盖前者（cap 不同时保留首次值并打印告警）。
     * <b>cap 逐字生效</b>，取而代之的是一条显式的预算校验：
     * 同一 lane 上 {@code Σ(各类型 cap) <= 窗口}，不满足就直接抛异常。
     *
     * @param actorType          类型名
     * @param cap                该类型的并发上限，必须 &gt;= 1
     * @param windowResolver     按 lane 取窗口（与 runtime 实际窗口同源）
     * @throws IllegalArgumentException {@code cap <= 0}
     * @throws IllegalStateException    cap 超过窗口，或该 lane {@code Σ(cap) > 窗口}
     */
    TypePermitGate typePermit(String actorType, int cap, WindowResolver windowResolver) {
        return typePermit(actorType, cap, "code", windowResolver, null);
    }

    /**
     * 同 {@link #typePermit(String, int, WindowResolver)}，并登记该类型的自动扩容策略供给器。
     *
     * @param source                 实际 cap 来源（code / config(<Type>)），用于只读观测
     * @param expansionPolicySupplier 策略供给器；{@code null} 视为「不扩容」
     */
    TypePermitGate typePermit(
            String actorType,
            int cap,
            String source,
            WindowResolver windowResolver,
            Supplier<ActorPermitExpansionPolicy> expansionPolicySupplier
    ) {
        if (cap <= 0) {
            throw new IllegalArgumentException(
                    "type cap must be >= 1, but was " + cap + ", actorType=" + actorType);
        }
        capRegistrationLock.lock();
        try {
            RegisteredCap existing = typeCaps.get(actorType);
            if (existing != null) {
                TypePermitGate gate = existing.gate();
                if (gate.maxConcurrentTasks() != cap) {
                    // 同一类型被不同 cap 重复注册时，保持首次 cap 并显式告警：静默失效比报错难查。
                    ActorLog.defaultLog.warn(
                            "<ActorManager> type cap already initialized, actorType={}, inUse={}, requested={}",
                            actorType, gate.maxConcurrentTasks(), cap);
                }
                return gate;
            }
            // lane 必须在锁内读：它与 registerType 写绑定是同一份状态，锁外读会与并发的注销交叉。
            TypeBinding binding = typeBindings.get(actorType);
            ActorLane lane = binding == null ? ActorLane.NORMAL : binding.lane();
            int window = windowResolver.windowOf(lane);
            requireCapFitsBudget(actorType, lane, window, cap);
            TypePermitGate permit = new TypePermitGate(cap);
            typeCaps.put(actorType, new RegisteredCap(
                    lane, permit, source == null || source.isBlank() ? "code" : source,
                    expansionPolicySupplier));
            logCapBudget(lane, window);
            return permit;
        } finally {
            capRegistrationLock.unlock();
        }
    }

    /**
     * 校验单类型 cap 与「该 lane cap 之和」都不超过窗口。超了就抛异常：超预算意味着有类型会被饿死。
     * <p>
     * 失败信息刻意包含<b>逐类型清单</b>：只说「Σ 超了」会让人不知道从哪个类型下手，
     * 而这条错误是要在启动期被读到并直接照做的。
     */
    private void requireCapFitsBudget(String actorType, ActorLane lane, int window, int requested) {
        if (requested > window) {
            throw new IllegalStateException(
                    "<ActorManager> type cap exceeds lane window: actorType=" + actorType
                            + ", requested=" + requested + ", window=" + window + ", lane=" + lane
                            + "。单类型 cap 不能超过 lane 窗口（它没有那么多并发位置可用）。"
                            + "两种修法：把该类型 cap 降到 <= " + window
                            + "，或把 lane 窗口抬上去（提高 windowFactor，或显式写 window）。");
        }
        Map<String, Integer> granted = capsOf(lane);
        int sum = 0;
        StringBuilder detail = new StringBuilder();
        for (Map.Entry<String, Integer> entry : granted.entrySet()) {
            sum += entry.getValue();
            detail.append(detail.length() == 0 ? "" : ", ").append(entry.getKey()).append('=').append(entry.getValue());
        }
        int total = sum + requested;
        if (total > window) {
            throw new IllegalStateException(
                    "<ActorManager> type cap budget exceeded on lane " + lane
                            + ": window=" + window + ", 已登记={" + detail + "}, 本次 actorType=" + actorType
                            + " cap=" + requested
                            + ", 合计=" + total + "（超出 " + (total - window) + "）。"
                            + "这条校验保证「任一类型都不会被别的类型饿死」：只要 Σ(cap) <= 窗口，"
                            + "类型 B 有消息时至少还剩 cap_B 个窗口许可给它。"
                            + "两种修法：把 lane 窗口抬到 >= " + total
                            + "（提高 windowFactor，或显式写 window=" + total + "），"
                            + "或把上面某个类型的 cap 降下来。"
                            + "注意：没有声明 cap 的类型不参与求和（它们共享剩余窗口）。");
        }
    }

    /**
     * 该 lane 已登记类型的「类型名 → cap」。返回只读快照，供校验与预算日志共用同一份数据。
     */
    private Map<String, Integer> capsOf(ActorLane lane) {
        Map<String, Integer> granted = new LinkedHashMap<>();
        for (Map.Entry<String, RegisteredCap> entry : typeCaps.entrySet()) {
            // 用许可条目自带的 lane，而不是反查 typeBindings：注销会先删绑定、后放 cap，
            // 中间这段窗口里反查会拿到 null 并错误回退到 NORMAL（见 typeCaps 的注释）。
            if (entry.getValue().lane() == lane) {
                granted.put(entry.getKey(), entry.getValue().gate().maxConcurrentTasks());
            }
        }
        return granted;
    }

    /**
     * 打印该 lane 的 cap 预算表。每次登记后打一行：这是「按类型分配限流」唯一的可见证据。
     */
    private void logCapBudget(ActorLane lane, int window) {
        Map<String, Integer> granted = capsOf(lane);
        int sum = 0;
        StringBuilder detail = new StringBuilder();
        for (Map.Entry<String, Integer> entry : granted.entrySet()) {
            sum += entry.getValue();
            detail.append(detail.length() == 0 ? "" : ", ").append(entry.getKey()).append('=').append(entry.getValue());
        }
        ActorLog.defaultLog.info(
                "<ActorManager> type cap budget, lane={}, window={}, types={{{}}}, sum={}, spare={}",
                lane, window, detail, sum, window - sum);
    }

    /**
     * 启动后校验：配置里每一条 {@code <Type name>} 都必须对应一个已登记的类型，否则直接失败。
     * <p>
     * 配置项没有对应实体，一定是笔误或代码删了没清配置 —— 静默忽略等于「以为限流了其实没有」。
     * 只应在启动完成、所有入口类都登记之后调用一次。
     *
     * @throws IllegalStateException 存在未匹配的 {@code <Type name>}
     */
    List<String> requireConfiguredTypesRegistered() {
        return requireConfiguredTypesRegistered(ActorRuntimeConfig.getInstance().configuredTypes());
    }

    /**
     * 同上，但由调用方给出「配置里声明了哪些类型」。
     * <p>
     * 单独一个重载是为了<b>可测</b>：发布的默认配置里不能带 {@code <Type>}
     * （它必须对应已登记类型，否则消费方一启动就失败），所以「配置声明了但没人登记」
     * 这条失败路径只能靠显式传一个集合来验证，不能依赖 classpath 上那份文件。
     *
     * @param configured 配置里声明的类型名（来自 {@code <Type name>}）
     * @throws IllegalStateException 存在未匹配的 {@code <Type name>}
     */
    List<String> requireConfiguredTypesRegistered(Set<String> configured) {
        if (configured == null || configured.isEmpty()) {
            return List.of();
        }
        Set<String> registered = registeredTypes();
        List<String> unmatched = new ArrayList<>();
        for (String type : configured) {
            if (!registered.contains(type)) {
                unmatched.add(type);
            }
        }
        if (!unmatched.isEmpty()) {
            throw new IllegalStateException(
                    "<ActorRuntimeConfig> configured <Type> has no registered actor type: " + unmatched
                            + ", registered=" + registered
                            + "。配置项没有对应实体（笔误，或代码删了没清配置）；"
                            + "静默忽略等于「以为限流了其实没有」，所以启动期直接失败。");
        }
        return List.of();
    }

    /**
     * 一条「类型 + lane + cap 许可」快照。观测面据此组装 {@code TypePermitStats}，
     * 而 {@code denied} 计数由调用方去 runtime 取（本类不认识 runtime）。
     */
    record PermitEntry(String actorType, ActorLane lane, TypePermitGate permit, String source) {
    }

    /**
     * 已发放 cap 的只读快照（只含<b>仍在绑定中</b>的类型）。
     * <p>
     * 绑定已被反注册（类型下线）的条目不返回：那说明该 cap 已经不再生效，报出来只会误导。
     */
    List<PermitEntry> permitEntries() {
        List<PermitEntry> result = new ArrayList<>(typeCaps.size());
        for (Map.Entry<String, RegisteredCap> entry : typeCaps.entrySet()) {
            TypeBinding binding = typeBindings.get(entry.getKey());
            if (binding == null) {
                continue;
            }
            result.add(new PermitEntry(entry.getKey(), entry.getValue().lane(),
                    entry.getValue().gate(), entry.getValue().source()));
        }
        return result;
    }

    /**
     * 清零所有类型 cap 的区间峰值。让 {@code TypePermitReporter} 每次上报后调它，
     * 好让「本周期峰值」有意义。
     * <p>
     * 只清峰值，<b>不动</b> {@code denied} 与许可本身：后者是累计计数器与并发控制，
     * 清掉会破坏语义（累计计数被清零后就再也答不出「这个类型总共被挡过多少次」）。
     */
    void resetTypePermitPeaks() {
        for (RegisteredCap cap : typeCaps.values()) {
            cap.gate().peakAndReset();
        }
    }
}
