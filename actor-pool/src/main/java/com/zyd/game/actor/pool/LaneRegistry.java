package com.zyd.game.actor.pool;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/**
 * lane 登记表（<b>包内可见</b>，不是对外 API）。对外入口是 {@link ActorLane#define}。
 *
 * <h2>为什么要一张登记表，而不是枚举</h2>
 * 枚举的常量集在编译期就封闭了：下游模块想加一个 lane 只能改 actor 模块本身。
 * 这与「lane 的<b>存在</b>由使用方决定、<b>容量</b>由配置决定」不符 ——
 * 而可丢性语义必须留在代码里（见 {@link LanePolicy}），所以既不能做成纯配置，
 * 也不能锁死在枚举上。登记表是这两条约束的交集。
 *
 * <h2>冻结（freeze）与调用顺序</h2>
 * 配置加载时会先 {@link #freeze()} 再校验「配置里的 lane 集合 == 已登记的 lane 集合」。
 * 冻结之后 {@link #define} 一律失败。这条顺序约束是<b>真实存在</b>的：
 * <ul>
 *   <li>{@code ActorRuntimeConfig} 与 {@code ActorManager} 都是进程内静态单例，
 *       首次被任何代码触碰就会加载配置（{@code ActorRuntimeFactory} 的静态字段即触发点）；</li>
 *   <li>所以消费方必须在<b>第一次触碰任何 Actor* 类之前</b>登记自己的 lane，
 *       通常放在它自己的入口类（{@code ActorTypeEntry} 子类）的静态初始化块里。</li>
 * </ul>
 * 若顺序错了，{@link #define} 抛出并直接说明「放在静态初始化块里」这个修法 ——
 * 不静默忽略，因为忽略的后果是「这个 lane 没有配置」，而窗口为 0 会让该 lane 的所有消息
 * 永久阻塞（比启动失败难查得多）。
 *
 * <h2>名字约束</h2>
 * {@code [A-Z][A-Z0-9_]*} 且长度 ≤ {@value #MAX_NAME_LENGTH}：
 * 大写是为了与枚举名（{@code CRITICAL} / {@code BEST_EFFORT}）保持一致，
 * 长度上限来自持久化契约 —— {@code actor_permit_expansion_log.Profile} 是 {@code VARCHAR(16)}，
 * 超出会在写扩容审计时才失败（那时已经扩容完毕，失败点离原因很远）。
 *
 * <p><b>并发</b>：所有方法都由同一把 {@link ReentrantLock} 互斥。只有一个实例（{@link #defaultRegistry()}），
 * 调用频率是启动期个位数，锁竞争不在热路径上。
 * <p>
 * 为什么不用 {@code synchronized}：本仓库约定生产代码禁用监视器锁（JDK 25 虚拟线程体系下
 * 存在载体线程 pin 的风险），见 {@code mainserver} 的源码卫生守卫。这里用可重入锁，
 * 是因为 {@link #freeze()} 持锁时会触发 {@link ActorLane} 的静态初始化，
 * 而那段静态初始化又会回调 {@link #register} —— 非可重入的锁会在这条路径上自锁。
 */
final class LaneRegistry {

    /**
     * lane 名长度上限。
     * <p>
     * 16 不是随手取的：扩容审计表 {@code actor_permit_expansion_log.Profile} 是 {@code VARCHAR(16)}，
     * 它存的就是 lane 名。名字超长会在运行期写审计时被 MySQL 截断或报错 ——
     * 那时扩容已经生效，失败点离「起了个太长的名字」很远。这里在登记期就挡住。
     */
    static final int MAX_NAME_LENGTH = 16;

    /** 大写字母开头，其余大写字母 / 数字 / 下划线。与内置 lane 名同一形状。 */
    private static final Pattern NAME_PATTERN = Pattern.compile("[A-Z][A-Z0-9_]*");

    /**
     * 进程内唯一登记表。{@link ActorLane} 的三个内置常量在它的类初始化里登记。
     */
    private static final LaneRegistry DEFAULT = new LaneRegistry();

    /** 保留登记顺序：监控与报告按这个顺序展示，与配置文件的书写顺序对照方便。 */
    private final Map<String, ActorLane> byName = new LinkedHashMap<>();

    /** 冻结标志。配置加载后置位，此后不再接受新 lane。 */
    private boolean frozen;

    /** 互斥锁（可重入：{@link #freeze()} 持锁期间会经 {@link ActorLane} 静态初始化回调 {@link #register}）。 */
    private final ReentrantLock lock = new ReentrantLock();

    /**
     * 构造一个<b>空</b>登记表（内置三个 lane 由 {@link ActorLane} 的静态初始化登记到默认表里）。
     * <p>
     * 为什么这里不顺手把三个内置 lane 塞进来：那样会在 {@code LaneRegistry} 的静态初始化里
     * 创建 {@link ActorLane}，而 {@code ActorLane} 的静态初始化又要拿默认登记表 ——
     * 同一个线程上互相初始化会读到<b>还没赋值</b>的 {@code DEFAULT}（null），
     * 结果是 {@code ExceptionInInitializerError}。单测要用带内置 lane 的独立表时走
     * {@link #withBuiltIns()}。
     */
    LaneRegistry() {
    }

    /**
     * 单测用：一个自带三个内置 lane 的<b>独立</b>登记表，与全局表互不影响。
     * <p>
     * 单测不能复用全局表：它一旦被配置加载冻结就无法复位，而 surefire 默认复用 JVM，
     * 结果会随用例执行顺序变化。
     */
    static LaneRegistry withBuiltIns() {
        LaneRegistry registry = new LaneRegistry();
        registry.define("CRITICAL", LanePolicy.critical());
        registry.define("NORMAL", LanePolicy.normal());
        registry.define("BEST_EFFORT", LanePolicy.bestEffort());
        return registry;
    }

    static LaneRegistry defaultRegistry() {
        return DEFAULT;
    }

    /**
     * 登记一个<b>已存在</b>的 lane 实例（内置常量的登记入口）。
     *
     * <p>与 {@link #define} 的区别：这里不创建新实例，只是把给定实例放进表里。
     * 内置三个常量必须先由 {@link ActorLane} 自己创建、再用本方法登记 ——
     * 若反过来在 {@link #define} 里创建，就会踩到 {@code ActorLane} 静态初始化的重入
     * （详见 {@code ActorLane} 静态块里的说明），表现为「同一个 lane 有两个实例」。
     *
     * @param lane 要登记的实例（名字必须合法）
     * @return 表里实际生效的实例（同策略重复登记时是既有那个）
     * @throws IllegalStateException    登记表已冻结，或同名但策略不同
     * @throws IllegalArgumentException 名字非法
     */
    ActorLane register(ActorLane lane) {
        Objects.requireNonNull(lane, "lane 不能为 null");
        lock.lock();
        try {
            validateName(lane.name());
            ActorLane existing = byName.get(lane.name());
            if (existing != null) {
                if (!existing.policy().equals(lane.policy())) {
                    throw new IllegalStateException(
                            "lane 重复登记且策略不一致: " + lane.name()
                                    + ", 已登记=" + existing.policy() + ", 本次=" + lane.policy()
                                    + "。同一个 lane 的丢弃语义只能有一个定义，请统一到一处。");
                }
                return existing;
            }
            if (frozen) {
                throw new IllegalStateException(
                        "actor lane 登记表已冻结，不能再新增 lane: " + lane.name()
                                + "。已登记=" + new TreeSet<>(byName.keySet()));
            }
            byName.put(lane.name(), lane);
            return lane;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 登记一个 lane。
     *
     * <p>同一名字重复登记时：<b>策略相同则幂等返回既有实例</b>（两个入口类各自登记同一个 lane
     * 是合理场景，不该因此启动失败）；策略不同则失败 —— 那是两份代码对同一个 lane 的语义
     * 有分歧，必须由人裁决。
     *
     * @param name   lane 名，必须匹配 {@code [A-Z][A-Z0-9_]*} 且不超过 {@value #MAX_NAME_LENGTH}
     * @param policy 该 lane 的语义
     * @return 登记后的 lane（重复登记时是既有实例）
     * @throws IllegalStateException    登记表已冻结
     * @throws IllegalArgumentException 名字非法，或同名但策略不同
     */
    ActorLane define(String name, LanePolicy policy) {
        Objects.requireNonNull(policy, "policy 不能为 null");
        lock.lock();
        try {
            String validated = validateName(name);
            if (frozen) {
                throw new IllegalStateException(
                        "actor lane 登记表已冻结，不能再新增 lane: " + validated
                                + "。配置已经加载完毕（lane 集合已定），此时新增的 lane 没有对应的 <Lane> 配置，"
                                + "窗口会是 0、该 lane 的所有消息永久阻塞。"
                                + "修法：把 ActorLane.define(...) 移到你的入口类（ActorTypeEntry 子类）的静态初始化块里，"
                                + "确保它早于任何 Actor* 类被触碰。已登记=" + new TreeSet<>(byName.keySet()));
            }
            ActorLane existing = byName.get(validated);
            if (existing != null) {
                if (!existing.policy().equals(policy)) {
                    throw new IllegalArgumentException(
                            "lane 重复登记且策略不一致: " + validated
                                    + ", 已登记=" + existing.policy() + ", 本次=" + policy
                                    + "。同一个 lane 的丢弃语义只能有一个定义，请统一到一处。");
                }
                return existing;
            }
            ActorLane lane = new ActorLane(validated, policy);
            byName.put(validated, lane);
            return lane;
        } finally {
            lock.unlock();
        }
    }

    /** 已登记的 lane，按登记顺序（不可变）。内置三个在最前，自定义的跟在后面。 */
    List<ActorLane> registered() {
        lock.lock();
        try {
            return Collections.unmodifiableList(new ArrayList<>(byName.values()));
        } finally {
            lock.unlock();
        }
    }

    /** 已登记的名字，按字典序（用于错误消息里的「可选值」清单，顺序固定才好比对）。 */
    Set<String> names() {
        lock.lock();
        try {
            return Collections.unmodifiableSet(new TreeSet<>(byName.keySet()));
        } finally {
            lock.unlock();
        }
    }

    /** 按名字查；未登记返回 {@code null}。 */
    ActorLane byName(String name) {
        if (name == null) {
            return null;
        }
        lock.lock();
        try {
            return byName.get(name);
        } finally {
            lock.unlock();
        }
    }

    boolean isFrozen() {
        lock.lock();
        try {
            return frozen;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 冻结登记表。由配置解析在读取 lane 之前调用，此后 {@link #define} 一律失败。
     *
     * <p><b>先把内置三个 lane 就位再冻结</b>：配置加载可能早于任何对 {@code ActorLane.CRITICAL}
     * 的引用（{@code ActorRuntimeConfig} 是静态单例，谁先被触碰取决于启动顺序）。
     * 触发 {@code ActorLane} 的静态初始化即可让三个常量登记进本表，
     * 而<b>不能</b>在本方法里自己 {@code define}：那样会与 {@code ActorLane} 的静态初始化
     * 互相重入，产生「同一个 lane 两个实例」（见 {@code ActorLane} 静态块的说明）。
     */
    void freeze() {
        lock.lock();
        try {
            if (frozen) {
                // 幂等：配置可被解析多次（单测、热更校验），第二次调用不该再尝试登记。
                return;
            }
            ActorLane.ensureInitialized();
            frozen = true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 校验 lane 名。
     *
     * <p>错误消息里回显原始名字：{@code "mail"} 这种小写写法是最常见的笔误，
     * 而只报「名字非法」会让人去翻配置，实际要改的是代码里的字面量。
     */
    static String validateName(String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("lane 名不能为空");
        }
        if (!name.equals(name.trim())) {
            throw new IllegalArgumentException(
                    "lane 名带首尾空白: 「" + name + "」（登记表按名字精确匹配，空白会让它变成另一个 lane）");
        }
        if (name.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException(
                    "lane 名过长: 「" + name + "」，长度 " + name.length() + " 超过上限 " + MAX_NAME_LENGTH
                            + "。上限来自 actor_permit_expansion_log.Profile 的 VARCHAR(16)，"
                            + "它存的就是 lane 名；超长会在运行期写扩容审计时才失败");
        }
        if (!NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "lane 名必须是大写字母开头的 [A-Z][A-Z0-9_]*: 「" + name + "」"
                            + "（大写是为了与 CRITICAL / BEST_EFFORT 这类内置名保持同一形状；"
                            + "小写或驼峰在配置里很难与类型名区分）");
        }
        return name;
    }
}