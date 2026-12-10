package com.zyd.game.actor.pool;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Actor 执行资源池（lane）。<b>lane 由代码声明、配置只给容量</b>。
 * <p>
 * 每个 lane 对应一个独立的 {@code ActorRuntime} 实例（一套窗口 + 一套调度器），
 * 所以 lane 之间的隔离是结构性的：{@code NORMAL} 里的热点类型吃不满 {@code CRITICAL} 的窗口。
 *
 * <h2>三个内置 lane</h2>
 * <ul>
 *   <li>{@link #CRITICAL}：关键路径。消息默认不可丢（{@code MUST_CONSUME}），
 *       提交 {@code DISCARD_ON_SHUTDOWN} 的消息会被<b>直接拒绝</b>（提交期抛异常）——
 *       关键消息不能因为某个调用点标记写错而被静默丢弃。背压是「等」而不是「拒」。</li>
 *   <li>{@link #NORMAL}：常规业务。可丢性由消息显式声明，背压是有界拒绝（邮箱满抛
 *       {@link java.util.concurrent.RejectedExecutionException}）。</li>
 *   <li>{@link #BEST_EFFORT}：可丢 / 可重建（压测驱动、统计采样）。默认关闭语义为
 *       {@code DISCARD_ON_SHUTDOWN}，小窗口 + 快丢，不值得占 CPU。</li>
 * </ul>
 *
 * <h2>下游怎么追加自己的 lane（2026-12-10 开放）</h2>
 * 三件套，缺一不可：
 * <pre>{@code
 * // 1) 入口类静态初始化块里登记（必须早于任何 Actor* 类被触碰）
 * static { ActorLane.define("MAIL", LanePolicy.normal()); }
 * // 2) 配置里加一段容量
 * <Lane name="MAIL" window="16" maxMessagesPerSchedule="24"/>
 * // 3) 声明类型时直接用这个常量
 * new ActorTypeEntry<>("mail", <自定义入口类里持有的 MAIL 字段>)
 * }</pre>
 * 第 3 步能持有一个强类型引用（而不是到处写字符串 {@code "MAIL"}）是本设计刻意保留的：
 * 名字写错在<b>编译期</b>就报错。若把 lane 改成纯配置（XML 里自己声明），类型声明就只剩字符串，
 * 错误会推迟到运行期 —— 那个代价比「多写一行 define」大得多。
 *
 * <h2>为什么语义（可丢性）不能配置</h2>
 * lane 决定「可丢 / 不可丢」这一语义。若运维能把 {@code CRITICAL} 的类型挪进
 * {@code BEST_EFFORT}，关键消息就会被静默丢弃 —— 那是语义破坏，不是调参。
 * 配置只能调容量（{@code <Lane window>}、{@code <Type cap>}），不能调语义；
 * 语义写在 {@link LanePolicy} 里，跟着代码走评审。
 *
 * <h2>不要为了调容量而新开 lane</h2>
 * 每多一个 lane 就多一套调度器与一套内存，成本随 lane 数线性上升。
 * 只想给某个热点类型限流用 {@code <Type cap>}；只想要更大并发就调该 lane 的窗口。
 * 新开 lane 的正当理由是「这批消息的丢弃语义与既有 lane 不同，且需要窗口隔离」。
 *
 * <h2>并发约定</h2>
 * 实例不可变（名字与策略在构造后不变），可跨线程使用；登记表的可变性只存在于启动期
 * （见 {@link LaneRegistry} 的冻结约束）。
 */
public final class ActorLane {

    /**
     * 关键路径：不可丢消息，背压为等待。
     * <p>
     * 当前没有类型进入这个 lane（2026-12-09 决策：空 lane，先建池）。进入判据是三条同时满足：
     * 量占比 &lt; 5%、延迟敏感、丢了是事故（资损 / 数据不一致 / 无法补偿）。
     */
    public static final ActorLane CRITICAL = new ActorLane("CRITICAL", LanePolicy.critical());

    /**
     * 常规业务：按消息声明可丢性，背压为有界拒绝。
     */
    public static final ActorLane NORMAL = new ActorLane("NORMAL", LanePolicy.normal());

    /**
     * 可丢 / 可重建：默认丢弃。
     */
    public static final ActorLane BEST_EFFORT = new ActorLane("BEST_EFFORT", LanePolicy.bestEffort());

    static {
        // 内置三个常量必须由本类<b>直接创建</b>、再登记进默认登记表。
        // 反过来写（常量 = define(...)）会有一个只在特定启动顺序下出现的缺陷：
        //   配置先加载 → LaneRegistry.freeze() → define("CRITICAL") → new ActorLane(...)
        //   → 触发本类静态初始化 → 本类的 CRITICAL 又去 define("CRITICAL")
        //   → 此时表里还没有这个 key（外层 put 尚未执行）→ 创建第二个实例并 put
        //   → 回到外层 define 再 put 一次，把表里的条目覆盖成第一个实例
        // 结果：ActorLane.CRITICAL 与配置里那个 key 不是同一个对象。由于 ActorLane 没有
        // equals/hashCode（按身份比较），查配置时会报 "actor lane not configured: CRITICAL"。
        // 2026-12-10 在 actor-pool 上实测到过；虚拟线程版只是恰好先初始化过本类才没暴露。
        LaneRegistry.defaultRegistry().register(CRITICAL);
        LaneRegistry.defaultRegistry().register(NORMAL);
        LaneRegistry.defaultRegistry().register(BEST_EFFORT);
    }

    private final String name;

    private final LanePolicy policy;

    ActorLane(String name, LanePolicy policy) {
        this.name = Objects.requireNonNull(name, "name 不能为 null");
        this.policy = Objects.requireNonNull(policy, "policy 不能为 null");
    }

    /**
     * 触发本类静态初始化（内置三个 lane 随之登记进默认登记表）。
     * <p>
     * 存在的唯一理由：配置加载可能早于任何对 {@code ActorLane.CRITICAL} 的引用，
     * 而配置校验需要登记表里已经有内置三个。调用任意静态方法都会触发静态初始化，
     * 所以这里留一个空方法作为显式触发点，比让 {@code LaneRegistry} 反向依赖
     * {@code ActorLane} 的常量更不容易再次踩到上面的重入缺陷。
     */
    static void ensureInitialized() {
    }

    /**
     * 登记一个新的 lane（<b>下游模块的扩展点</b>）。
     *
     * <p>必须在<b>第一次触碰任何 Actor* 类之前</b>调用，通常是入口类（{@code ActorTypeEntry} 子类）
     * 的静态初始化块。配置加载后登记表会被冻结，此后再调用会抛 {@link IllegalStateException}，
     * 消息里会说明改放哪里。
     *
     * <p>同一名字重复登记：策略相同则幂等返回既有实例（两个入口类各自登记同一个 lane 是合理的），
     * 策略不同则失败（同一个 lane 的丢弃语义只能有一个定义）。
     *
     * @param name   lane 名，{@code [A-Z][A-Z0-9_]*}，长度 ≤ 16（持久化列宽）
     * @param policy 该 lane 的语义，见 {@link LanePolicy}
     * @return 登记后的 lane
     * @throws IllegalArgumentException 名字非法，或同名但策略不同
     * @throws IllegalStateException    配置已加载、登记表已冻结
     */
    public static ActorLane define(String name, LanePolicy policy) {
        return LaneRegistry.defaultRegistry().define(name, policy);
    }

    /**
     * 已登记的全部 lane，按登记顺序（内置三个在前）。
     * <p>
     * 这是 {@code values()} 的替代品。启动路径（建池、监控、报告）都用它，
     * 不要自己写死 lane 名单 —— 写死就会漏掉下游登记的 lane，而漏掉的表现为
     * 「那个 lane 的监控/诊断永远为空」，不报错。
     */
    public static List<ActorLane> registered() {
        return LaneRegistry.defaultRegistry().registered();
    }

    /** 已登记的名字（字典序），用于错误消息里的候选清单。 */
    static Set<String> names() {
        return LaneRegistry.defaultRegistry().names();
    }

    /** 按名字查已登记的 lane；未登记返回 {@code null}。 */
    static ActorLane byName(String name) {
        return LaneRegistry.defaultRegistry().byName(name);
    }

    /**
     * 按名字取已登记的 lane（<b>对外</b>；枚举时代的 {@code valueOf} 的替代品）。
     *
     * <p>保留这个签名是为了让「从命令行/配置读到一个 lane 名」的调用点不用改写法
     * （实例：压测工具的 {@code --lane=NORMAL}）。它与 {@link #byName} 的区别是
     * 不返回 {@code null}：读到一个不认识的名字属于调用方错误，静默得到 {@code null}
     * 会把失败推到一个更远的空指针上。
     *
     * @param name lane 名
     * @return 已登记的 lane
     * @throws IllegalArgumentException 名字未登记（消息里带已登记清单）
     */
    public static ActorLane valueOf(String name) {
        ActorLane lane = LaneRegistry.defaultRegistry().byName(name);
        if (lane == null) {
            throw new IllegalArgumentException(
                    "unknown actor lane: " + name + ", registered=" + names());
        }
        return lane;
    }

    /** 冻结登记表（配置解析读取 lane 之前调用）。包内可见：只有启动路径该调它。 */
    static void freeze() {
        LaneRegistry.defaultRegistry().freeze();
    }

    /** lane 名。它是配置节点的 {@code name} 属性值，也是审计表里存的字符串。 */
    public String name() {
        return name;
    }

    /** 该 lane 的语义（可丢性）。容量不在这里，容量在配置里。 */
    public LanePolicy policy() {
        return policy;
    }

    /**
     * 该 lane 下消息的默认关闭语义。入口类没显式覆盖时用它。
     * <p>
     * {@code BEST_EFFORT} 默认可丢，是因为它的成员本来就是「丢了还能重建」的
     * （压测驱动、统计采样）；{@code CRITICAL} 与 {@code NORMAL} 默认必须消费。
     * 注意 {@code CRITICAL} 还会在提交期拒绝显式的 {@code DISCARD_ON_SHUTDOWN}，
     * 因此这条默认值不是「可以靠调用点绕过」的约定。
     */
    public ActorShutdownDisposition defaultShutdownDisposition() {
        return policy.defaultShutdownDisposition();
    }

    /**
     * 是否在提交期拒绝显式声明可丢的消息。
     * <p>
     * 这是 {@code CRITICAL} 的语义强制点：只靠默认值不够（默认值可以被显式覆盖），
     * 所以提交路径要按这个标志直接拒绝。
     */
    public boolean rejectsDiscardOnShutdown() {
        return policy.rejectsDiscardOnShutdown();
    }

    /** 日志与报告里显示 lane 名，而不是 {@code ActorLane@1a2b}。 */
    @Override
    public String toString() {
        return name;
    }
}
