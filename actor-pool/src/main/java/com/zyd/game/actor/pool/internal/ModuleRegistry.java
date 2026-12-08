package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorMailboxConfig;
import com.zyd.game.actor.pool.ActorMailboxConfigResolver;
import com.zyd.game.actor.pool.ActorPermitExpansion;
import com.zyd.game.actor.pool.ActorPermitExpansionPolicy;
import com.zyd.game.actor.pool.ActorRuntimeProfile;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * <b>模块登记表 + 模块额度表</b>（包内可见，只给框架自己用）。
 * <p>
 * <b>为什么从 {@link ActorManager} 拆出来</b>：那个类此前同时承担"按模块登记/注销 + 额度预算校验"
 * 与"按 actorId 路由到 runtime + 转发提交"两件事。前者有<b>自己的一把锁</b>
 * （{@link #modulePermitRegistrationLock}）与一整套不变量（一个 module 一个入口类、
 * 注销后遗留邮箱守卫、Σ额度 ≤ 窗口），后者是纯转发。拆分之后，读"路由与提交"的人不必翻过预算校验，
 * 读"额度为什么不生效"的人也不必翻过 10 个 submit 重载。
 *
 * <h2>它保护的不变量（改这里之前必读）</h2>
 * <ul>
 *   <li><b>一个 module 只能绑一个入口类</b>：{@link #registerModule} 用 {@code entryType} 身份比较；
 *       违反的后果是 actor 工厂被静默换掉，{@code StatefulModuleActorEntry} 的注入类型不再可信；</li>
 *   <li><b>同一档位 Σ(各模块额度) ≤ 窗口</b>：{@link #modulePermit} 在同一把锁内完成
 *       "读全量 + 求和 + 校验 + 写入"；换成 {@code ConcurrentHashMap.compute} 只锁一个桶，
 *       两个不同模块并发登记会双双通过校验（这正是要防的情况）；</li>
 *   <li><b>注销过的 module 重新绑定前必须没有遗留邮箱</b>：否则新周期会命中旧 actor 实例
 *       （跨周期状态串味）。判定要问 runtime，所以通过 {@link OrphanGuard} 回调出去 ——
 *       本类不认识 {@link ActorRuntime}。</li>
 * </ul>
 *
 * <h2>并发约定</h2>
 * 两张表是 {@code ConcurrentHashMap}（读路径无锁）；只有<b>写</b>（登记、注销、发额度、释放额度）
 * 走 {@link #modulePermitRegistrationLock}。派发与执行路径只读已建好的
 * {@link ModulePermitGate}，不碰这把锁，所以它不会成为吞吐瓶颈。
 *
 * <h2>依赖方向</h2>
 * 本类<b>不认识</b> {@code ActorRuntime}、也不认识 dispatcher / 回收器 / 观测面。
 * 需要 runtime 侧信息的两处（遗留邮箱守卫、{@code denied} 计数）都由调用方以回调/参数给出。
 */
final class ModuleRegistry {
    /**
     * 一个 module 的绑定信息：档位、mailbox 参数解析器、入口类。
     *
     * @param profile   该模块跟谁共享窗口
     * @param resolver  该模块的 mailbox 创建参数解析器
     * @param entryType 绑定该 module 的入口类（用于阻止同名 module 被另一个入口静默接管）
     */
    record ModuleBinding(ActorRuntimeProfile profile, ActorMailboxConfigResolver resolver, Class<?> entryType) {
    }
    /**
     * 遗留邮箱守卫：注销过的 module 重新绑定时，若目标档位仍留着该 module 的邮箱，必须<b>抛异常</b>。
     * <p>
     * 做成回调而不是让本类去问 runtime：登记表不该认识运行时（否则两个类互相依赖，
     * 而拆分它们的目的正是让"额度为什么没生效"与"消息怎么被调度"能分开读）。
     */
    @FunctionalInterface
    interface OrphanGuard {
        void requireNoOrphanMailboxes(String module, ActorRuntimeProfile profile);
    }
    /**
     * 按档位取窗口。由调用方提供，保证"校验用的窗口"与"runtime 实际使用的窗口"同源 ——
     * 两处各算一遍必然漂移，而漂移的表现是"校验说没超、运行时却不够用"。
     */
    @FunctionalInterface
    interface WindowResolver {
        int windowOf(ActorRuntimeProfile profile);
    }
    /** module → 档位与解析器绑定。按 module 名路由，提交方不必携带档位参数。 */
    private final Map<String, ModuleBinding> moduleBindings = new ConcurrentHashMap<>();
    /**
     * module → 模块级共享并发许可（峰值也放在许可里）。
     * <p>
     * 我把许可与它登记时所属的<b>档位</b>一起存（{@link RegisteredPermit}），而不是只在
     * {@code moduleBindings} 里记档位：注销流程会先删绑定、再等存量邮箱摘除（最长 15 秒），
     * 最后才 {@link #releaseModulePermit}。若预算校验靠"查绑定"反推档位，那 15 秒里
     * 正在卸载的 SWORN 模块会因找不到绑定而<b>被错算进 GLOBAL</b>，可能误拒 GLOBAL 新模块登记。
     * 记在许可条目上后，档位在整段卸载窗口内保持准确。
     */
    private final Map<String, RegisteredPermit> modulePermits = new ConcurrentHashMap<>();
    /** 被注销过的 module：重绑时校验遗留邮箱。 */
    private final Set<String> retiredModules = ConcurrentHashMap.newKeySet();
    /**
     * 一条已发放的模块许可：登记时的档位 + 许可本体 + 该模块声明的扩容策略。
     * <p>
     * 档位在这里冗余存一份是刻意的（{@link #moduleBindings} 里也有），见 {@link #modulePermits} 的注释。
     * <p>
     * 扩容策略存的是<b>供给器</b>而不是值：模块入口在构造器里登记，那一刻子类字段还没初始化，
     * 若当时就去问 {@code modulePermitExpansionPolicy()}，拿到的一定是"未初始化"的答案。
     * 供给器把这次调用推迟到真正要扩容时（周期上报线程），那时对象早已构造完成。
     */
    private record RegisteredPermit(
            ActorRuntimeProfile profile,
            ModulePermitGate gate,
            Supplier<ActorPermitExpansionPolicy> expansionPolicySupplier
    ) {
        ActorPermitExpansionPolicy expansionPolicy() {
            ActorPermitExpansionPolicy policy = expansionPolicySupplier == null ? null : expansionPolicySupplier.get();
            return policy == null ? ActorPermitExpansionPolicy.none() : policy;
        }
    }
    /**
     * 模块额度登记的互斥锁（显式 {@link ReentrantLock}，仓库约定禁用 {@code synchronized}）。
     * <p>
     * <b>它保护的不变量</b>：同一档位上 {@code Σ(各模块额度) <= 窗口}。
     * <p>
     * 为什么必须有这把锁：额度登记的"读全量 + 校验 + 写入"是一个复合操作，
     * 而 {@code ConcurrentHashMap.compute} 只锁<b>一个桶</b> —— 两个不同模块（不同桶）
     * 并发登记时，各自的求和都看不到对方，于是<b>双双通过校验</b>，
     * 结果 Σ 超出窗口而没有任何人报错。那正是这个校验要防的情况，所以必须在同一把锁下完成。
     * <p>
     * 与哪条路径互斥：只与其它模块登记/注销互斥（启动期为主，或某模块首次被访问时的类初始化）。
     * <b>不与任何热路径互斥</b> —— 派发/执行路径只读已经建好的 {@link ModulePermitGate}。
     */
    private final ReentrantLock modulePermitRegistrationLock = new ReentrantLock();
    /**
     * 登记模块的档位与解析器。
     * <p>
     * 注意顺序：并发许可的预算上限取决于该 module 绑定的档位，
     * 因此应先调用本方法、再调用 {@link #modulePermit}（{@code ModuleActorEntry} 已按此顺序实现）。
     * <p>
     * <b>为什么全程持锁</b>：本方法的"查是否存在 → 校验入口类 → 写绑定"是复合操作。释放锁后
     * 两个不同入口类并发登记同一 module，可能双双通过 {@code existing == null} 检查，后写者静默覆盖
     * 前者 —— 而这正是"一个 module 只能有一个入口类"要防的情况（工厂被换掉、注入类型不再可信）。
     * 锁内只做内存表的读写与 {@code orphanGuard} 的快照读，不阻塞、不回入本类锁，无死锁风险。
     *
     * @throws IllegalArgumentException 任一参数为空/空白
     * @throws IllegalStateException    module 已绑定到其它入口类，或有上一周期的遗留邮箱
     */
    void registerModule(String module, ActorRuntimeProfile profile, ActorMailboxConfigResolver resolver,
                        Class<?> entryType, OrphanGuard orphanGuard) {
        if (module == null || module.isBlank() || profile == null || resolver == null || entryType == null) {
            throw new IllegalArgumentException(
                    "registerModule requires non-blank module and non-null profile/resolver/entryType, module=" + module);
        }
        modulePermitRegistrationLock.lock();
        try {
            ModuleBinding existing = moduleBindings.get(module);
            if (existing != null && existing.entryType() != entryType) {
                throw new IllegalStateException(
                        "actor module already bound to another entry class: module=" + module
                                + ", boundEntry=" + existing.entryType().getName()
                                + ", newEntry=" + entryType.getName()
                                + "; 一个 module 只能有一个入口类（否则 actor 工厂会被覆盖，注入实例类型不再可信）");
            }
            if (retiredModules.contains(module)) {
                // 注销过的 module 再次绑定时，我要求没有遗留邮箱：否则新周期会复用旧 actor 实例（跨周期状态串味）。
                orphanGuard.requireNoOrphanMailboxes(module, profile);
                retiredModules.remove(module);
            }
            moduleBindings.put(module, new ModuleBinding(profile, resolver, entryType));
        } finally {
            modulePermitRegistrationLock.unlock();
        }
    }
    /**
     * 移除模块绑定并返回它绑定的档位。我把"记住注销过"也放在这里，
     * 好让 {@link #registerModule} 的守卫只依赖本类的状态。
     * <p>
     * 与 {@link #registerModule} 用同一把锁串行化：否则"注销"与"另一个入口类登记同一 module"并发时，
     * 可能出现"注销校验通过 → 登记写入新绑定 → 注销删掉新绑定"的交叉，把一次成功的登记悄悄抹掉。
     *
     * @throws IllegalArgumentException 参数为空/空白
     * @throws IllegalStateException    module 未登记，或当前绑定的不是 {@code entryType}
     */
    ActorRuntimeProfile unregisterModule(String module, Class<?> entryType) {
        if (module == null || module.isBlank() || entryType == null) {
            throw new IllegalArgumentException(
                    "unregisterModule requires non-blank module and non-null entryType, module=" + module);
        }
        modulePermitRegistrationLock.lock();
        try {
            ModuleBinding binding = moduleBindings.get(module);
            if (binding == null) {
                throw new IllegalStateException("actor module not registered: module=" + module);
            }
            if (binding.entryType() != entryType) {
                throw new IllegalStateException(
                        "actor module is bound to another entry class: module=" + module
                                + ", boundEntry=" + binding.entryType().getName()
                                + ", unregisterBy=" + entryType.getName());
            }
            // 我把它当成"已完成"：并发下可能已被别人移除（例如同一入口类的两次注销）。
            moduleBindings.remove(module, binding);
            // 我记住"这个 module 被注销过"：下次绑定前必须校验有没有遗留邮箱。
            retiredModules.add(module);
            return binding.profile();
        } finally {
            modulePermitRegistrationLock.unlock();
        }
    }
    /**
     * 释放某个模块的额度登记。我要求把额度还给该档位的预算，否则反复重绑会把预算吃光。
     * <p>
     * 为什么必须还：额度预算是"同一档位 Σ(额度) &lt;= 窗口"，登记只增不减的话，
     * 反复注销/重绑同一模块会把预算吃光，最后连它自己都注册不回来
     * （表现是"重启后能起、热重载后起不来"）。所以注销路径与用例清理都走这里。
     * <p>
     * 只摘除登记，<b>不动</b>已经在跑的邮箱：那些邮箱仍持有自己的许可对象，
     * 收尾时归还到旧对象上 —— 这与"先摘登记，再处理存量邮箱"的卸载顺序一致。
     */
    void releaseModulePermit(String module) {
        modulePermitRegistrationLock.lock();
        try {
            modulePermits.remove(module);
        } finally {
            modulePermitRegistrationLock.unlock();
        }
    }
    /** 该 module 是否仍在绑定中（用于"拒绝丢弃活跃模块的邮箱"这条护栏）。 */
    boolean isBound(String module) {
        return module != null && moduleBindings.containsKey(module);
    }
    /** 该 module 的绑定；未登记时返回 {@code null}。 */
    ModuleBinding bindingOf(String module) {
        return module == null ? null : moduleBindings.get(module);
    }
    /** 该 module 的共享并发许可；未发放时返回 {@code null}。 */
    ModulePermitGate permitOf(String module) {
        RegisteredPermit registered = module == null ? null : modulePermits.get(module);
        return registered == null ? null : registered.gate();
    }
    /**
     * 按 actorId 找该 module 的 mailbox 参数解析器并求值；未登记或解析器返回 null 时用默认配置。
     * <p>
     * 我在未登记时<b>不抛异常</b>：这个方法在邮箱创建路径上被调用，而"未登记"此时已经被
     * 提交路径的 {@code runtimeFor} 挡过一次；返回默认配置让"邮箱已建、模块刚被注销"这个
     * 竞态窗口仍然能建出邮箱（随后消息会因 runtime 关闭而快速失败），比在建邮箱时抛异常更好定位。
     */
    ActorMailboxConfig resolveMailboxConfig(String actorId) {
        ActorKey actorKey = ActorKey.decode(actorId);
        if (actorKey == null) {
            return ActorMailboxConfig.DEFAULT;
        }
        ModuleBinding binding = moduleBindings.get(actorKey.module());
        if (binding == null) {
            return ActorMailboxConfig.DEFAULT;
        }
        ActorMailboxConfig config = binding.resolver().resolve(actorId);
        return config == null ? ActorMailboxConfig.DEFAULT : config;
    }
    /**
     * 已登记模块的只读名字集合。我保证它只读、不创建任何东西 —— 观测路径不该有副作用。
     * <p>
     * 用途：和 {@code ActorRuntimeConfig.modulePermitOverrides()} 的键做差集，
     * 找出"配置了 {@code <Module>} 但没有任何模块登记"的名字 —— 那些覆盖永远不会生效，
     * 而过去的表现是<b>静默回退到 Common 默认值</b>，只有对着启动日志逐条比对才能发现。
     */
    Set<String> registeredModules() {
        return Set.copyOf(moduleBindings.keySet());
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
     * @param module             模块名；未登记时按 GLOBAL 档位算预算（与历史行为一致）
     * @param maxConcurrentTasks 期望的并发额度，必须 &gt;= 1；<b>该值会逐字生效</b>
     * @param windowResolver     按档位取窗口（由调用方提供，保证与 runtime 实际窗口同源）
     * @throws IllegalArgumentException {@code maxConcurrentTasks <= 0} 时抛出：额度为 0 会让该模块所有消息
     *                                  永久阻塞，并持续占用 runtime 并发许可，必须直接拒绝而不是默认成 1。
     * @throws IllegalStateException    额度超过窗口，或该档位 {@code Σ(额度) > 窗口} 时抛出。
     *                                  这两种配置都无法满足"模块之间互不饿死"，必须在启动期暴露。
     */
    ModulePermitGate modulePermit(String module, int maxConcurrentTasks, WindowResolver windowResolver) {
        return modulePermit(module, maxConcurrentTasks, windowResolver, null);
    }
    /**
     * 同 {@link #modulePermit(String, int, WindowResolver)}，并登记该模块的<b>自动扩容策略供给器</b>。
     * <p>
     * 供给器的作用与"为什么不是策略值"见 {@link RegisteredPermit}：
     * 它由 {@code ModuleActorEntry} 以 {@code this::modulePermitExpansionPolicy} 传入，
     * 真正取值发生在扩容时（那时子类早已构造完成）。
     *
     * @param expansionPolicySupplier 策略供给器；{@code null} 视为"不扩容"
     */
    ModulePermitGate modulePermit(
            String module,
            int maxConcurrentTasks,
            WindowResolver windowResolver,
            Supplier<ActorPermitExpansionPolicy> expansionPolicySupplier
    ) {
        if (maxConcurrentTasks <= 0) {
            throw new IllegalArgumentException(
                    "module maxConcurrentTasks must be >= 1, but was " + maxConcurrentTasks
                            + ", module=" + module);
        }
        modulePermitRegistrationLock.lock();
        try {
            RegisteredPermit existing = modulePermits.get(module);
            if (existing != null) {
                ModulePermitGate gate = existing.gate();
                if (gate.maxConcurrentTasks() != maxConcurrentTasks) {
                    // 同一模块被不同额度重复注册时，我保持首次额度并显式告警：静默失效比报错难查。
                    ActorLog.defaultLog.warn(
                            "<ActorManager> module permit already initialized, module={}, inUse={}, requested={}",
                            module, gate.maxConcurrentTasks(), maxConcurrentTasks
                    );
                }
                return gate;
            }
            // 档位必须在锁内读：它与 registerModule 写绑定是同一份状态，锁外读会与并发的注销交叉。
            ModuleBinding binding = moduleBindings.get(module);
            ActorRuntimeProfile profile = binding == null ? ActorRuntimeProfile.GLOBAL : binding.profile();
            int window = windowResolver.windowOf(profile);
            requirePermitFitsBudget(module, profile, window, maxConcurrentTasks);
            ModulePermitGate permit = new ModulePermitGate(maxConcurrentTasks);
            modulePermits.put(module, new RegisteredPermit(profile, permit, expansionPolicySupplier));
            logPermitBudget(profile, window);
            return permit;
        } finally {
            modulePermitRegistrationLock.unlock();
        }
    }
    /**
     * 校验单模块额度与"该档位额度之和"都不超过窗口。我要求超了就抛异常：超预算意味着有模块会被饿死。
     * <p>
     * 失败信息刻意包含<b>逐模块清单</b>：只说"Σ 超了"会让人不知道从哪个模块下手，
     * 而这条错误是要在启动期被读到并直接照做的。
     */
    private void requirePermitFitsBudget(String module, ActorRuntimeProfile profile, int window, int requested) {
        if (requested > window) {
            throw new IllegalStateException(
                    "<ActorManager> module permit exceeds runtime window: module=" + module
                            + ", requested=" + requested + ", window=" + window + ", profile=" + profile
                            + "。单模块额度不能超过窗口（它没有那么多并发位置可用）。"
                            + "两种修法：把该模块额度降到 <= " + window
                            + "，或把窗口抬上去（提高 windowFactor，或在该档位节点显式写 maxConcurrentTasks）。");
        }
        Map<String, Integer> granted = permitsOf(profile);
        int sum = 0;
        StringBuilder detail = new StringBuilder();
        for (Map.Entry<String, Integer> entry : granted.entrySet()) {
            sum += entry.getValue();
            detail.append(detail.length() == 0 ? "" : ", ").append(entry.getKey()).append('=').append(entry.getValue());
        }
        int total = sum + requested;
        if (total > window) {
            throw new IllegalStateException(
                    "<ActorManager> module permit budget exceeded on profile " + profile
                            + ": window=" + window + ", 已登记={" + detail + "}, 本次 module=" + module
                            + " requested=" + requested
                            + ", 合计=" + total + "（超出 " + (total - window) + "）。"
                            + "这条校验保证「任一模块都不会被别的模块饿死」：只要 Σ(额度) <= 窗口，"
                            + "模块 B 有消息时至少还剩 额度_B 个窗口许可给它。"
                            + "两种修法：把窗口抬到 >= " + total
                            + "（提高 windowFactor，或在该档位节点显式写 maxConcurrentTasks=" + total + "），"
                            + "或把上面某个模块的额度降下来。");
        }
    }
    /**
     * 该档位已登记模块的"模块名 → 额度"。我返回只读快照，供校验与预算日志共用同一份数据。
     */
    /**
     * 按观测到的"被额度挡回去"次数，尝试给某模块扩容一步（只能增、绝不减）。
     * <p>
     * <b>调用方</b>：{@code ModulePermitReporter} 的周期上报，且只在 {@code deniedInWindow > 0}
     * 时调用 —— 那是唯一"确定额度不够"的证据（见 {@code ModulePermitStats#deniedAcquires()}）。
     * <p>
     * <b>为什么要在这把锁里做</b>：扩容会改变"该档位 Σ(额度)"，而登记也在同一把锁里做同样的求和。
     * 放进 {@code ConcurrentHashMap} 的锁外/桶内都没用 —— 两个不同模块（不同桶）的
     * "扩容 + 登记"会各自看不到对方，双双通过校验，Σ 超出窗口而没人报错。
     * 这与 {@link #requirePermitFitsBudget} 是同一个不变量的两面。
     * <p>
     * <b>被夹住是正常结果</b>：目标额度会先按 {@code maxPermits} 夹一次（策略里做），
     * 再按"窗口 - 其它模块额度"夹一次。夹完之后不比当前大，说明窗口已经分完，
     * 此时唯一的出路是抬窗口（{@code windowFactor} / 档位 {@code maxConcurrentTasks}），
     * 而不是继续调这个模块 —— 返回 {@code null} 让调用方不去打"扩了"的假日志。
     *
     * @param module          模块名；未登记时返回 {@code null}
     * @param deniedInWindow  触发这次扩容的本周期拒绝次数（写进事件，供事后回看判据）
     * @param windowResolver  按档位取窗口（与登记校验同源）
     * @return 真的扩了返回事件；策略关闭 / 已到上限 / 窗口无余量时返回 {@code null}
     */
    ActorPermitExpansion tryExpandPermit(String module, long deniedInWindow, WindowResolver windowResolver) {
        modulePermitRegistrationLock.lock();
        try {
            RegisteredPermit registered = modulePermits.get(module);
            if (registered == null) {
                return null;
            }
            ActorPermitExpansionPolicy policy = registered.expansionPolicy();
            if (!policy.enabled()) {
                return null;
            }
            ModulePermitGate gate = registered.gate();
            int current = gate.maxConcurrentTasks();
            int target = policy.nextPermit(current);
            if (target <= current) {
                return null;
            }
            ActorRuntimeProfile profile = registered.profile();
            int window = windowResolver.windowOf(profile);
            int others = 0;
            for (Map.Entry<String, RegisteredPermit> entry : modulePermits.entrySet()) {
                RegisteredPermit other = entry.getValue();
                if (other.profile() == profile && !entry.getKey().equals(module)) {
                    others += other.gate().maxConcurrentTasks();
                }
            }
            int room = window - others;
            if (target > room) {
                target = room;
            }
            if (target <= current || !gate.expandTo(target)) {
                return null;
            }
            return new ActorPermitExpansion(module, profile, current, target, deniedInWindow, policy.maxPermits());
        } finally {
            modulePermitRegistrationLock.unlock();
        }
    }
    /**
     * 该档位已登记模块的"模块名 → 额度"。我返回只读快照，供校验与预算日志共用同一份数据。
     */
    private Map<String, Integer> permitsOf(ActorRuntimeProfile profile) {
        Map<String, Integer> granted = new LinkedHashMap<>();
        for (Map.Entry<String, RegisteredPermit> entry : modulePermits.entrySet()) {
            // 我用许可条目自带的档位，而不是反查 moduleBindings：注销会先删绑定、后放许可，
            // 中间这段窗口里反查会拿到 null 并错误回退到 GLOBAL（见 modulePermits 的注释）。
            if (entry.getValue().profile() == profile) {
                granted.put(entry.getKey(), entry.getValue().gate().maxConcurrentTasks());
            }
        }
        return granted;
    }
    /**
     * 打印该档位的额度预算表。我要求每次登记后打一行：这是"按模块分配资源"唯一的可见证据。
     * <p>
     * <b>为什么值得单独打一行</b>：旧设计（分母收敛）最大的问题之一是"看不出为什么是这个数" ——
     * 只有被裁时才有一行 warn，而"没被裁"与"裁到了刚好等于配置值"在日志里长得一样。
     * 这行把"窗口、各模块额度、合计、余量"一次说清，运维据此就能回答
     * "还能不能再给某个模块加额度"。
     */
    private void logPermitBudget(ActorRuntimeProfile profile, int window) {
        Map<String, Integer> granted = permitsOf(profile);
        int sum = 0;
        StringBuilder detail = new StringBuilder();
        for (Map.Entry<String, Integer> entry : granted.entrySet()) {
            sum += entry.getValue();
            detail.append(detail.length() == 0 ? "" : ", ").append(entry.getKey()).append('=').append(entry.getValue());
        }
        ActorLog.defaultLog.info(
                "<ActorManager> module permit budget, profile={}, window={}, modules={{{}}}, sum={}, spare={}",
                profile, window, detail, sum, window - sum);
    }
    /**
     * 一条"模块 + 档位 + 许可"快照。观测面据此组装 {@code ModulePermitStats}，
     * 而 {@code denied} 计数由调用方去 runtime 取（本类不认识 runtime）。
     */
    record PermitEntry(String module, ActorRuntimeProfile profile, ModulePermitGate permit) {
    }
    /**
     * 已发放许可的只读快照（只含<b>仍在绑定中</b>的模块）。
     * <p>
     * 绑定已被反注册（模块下线）的条目<b>不返回</b>：那说明该额度已经不再生效，报出来只会误导。
     */
    List<PermitEntry> permitEntries() {
        List<PermitEntry> result = new ArrayList<>(modulePermits.size());
        for (Map.Entry<String, RegisteredPermit> entry : modulePermits.entrySet()) {
            ModuleBinding binding = moduleBindings.get(entry.getKey());
            if (binding == null) {
                continue;
            }
            // 档位优先用许可条目自带的（与预算校验同源）；绑定仍在时两者一致。
            result.add(new PermitEntry(entry.getKey(), entry.getValue().profile(), entry.getValue().gate()));
        }
        return result;
    }
    /**
     * 清零所有模块的区间峰值。我让 {@code ModulePermitReporter} 每次上报后调它，好让"本周期峰值"有意义。
     * <p>
     * 为什么由上报方主动清零，而不是让采集方自己算"上次上报以来的峰值"：上报是唯一知道
     * "一个区间有多长"的地方（周期可配），把区间边界交给它，峰值语义才能和
     * {@code denied} 的"本周期增量"对齐 —— 两行数字出自同一个区间，读的人才能放在一起比。
     * <p>
     * 只清峰值，<b>不动</b> {@code denied} 与许可本身：后者是累计计数器与并发控制，
     * 清掉会破坏语义（累计计数被清零后就再也答不出"这个模块总共被挡过多少次"）。
     */
    void resetModulePermitPeaks() {
        for (RegisteredPermit permit : modulePermits.values()) {
            permit.gate().peakAndReset();
        }
    }
}
