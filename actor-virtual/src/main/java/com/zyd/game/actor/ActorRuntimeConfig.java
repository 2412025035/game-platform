package com.zyd.game.actor;

import com.zyd.game.actor.internal.ActorRuntimeDefaults;
import com.zyd.game.actor.internal.ActorRuntimeFactory;

import java.io.InputStream;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

/**
 * Actor 运行时配置中心（不可变模型 + 访问器）。
 * <p>
 * 配置文件：classpath 下的 {@code actor/actor_runtime.xml}，结构为
 * {@code <Common>} + <b>每个已登记 lane 一个</b> {@code <Lane>} + 可选的 {@code <Type>}：
 * <ul>
 *   <li>{@code Common}：跨 lane 共用项（{@code readyQueueCapacity}）；</li>
 *   <li>{@code Lane}：每个执行资源池一份（窗口、时间片、邮箱容量、生命周期）。
 *       {@code name} 必须是已登记 lane 的名字（内置 {@code CRITICAL} / {@code NORMAL} /
 *       {@code BEST_EFFORT}，或下游用 {@link ActorLane#define} 登记的自定义 lane）；</li>
 *   <li>{@code Type}：<b>只给实测热点</b>声明类型级 cap（{@code name} + {@code cap}）。
 *       没有 {@code <Type>} 的类型走 lane 共享窗口，<b>新增类型零配置</b>。</li>
 * </ul>
 *
 * <h2>lane 集合是「代码登记 == 配置声明」的等号</h2>
 * 少了不行（窗口会退化为 0、消息永久阻塞），多了也不行（配了却没人用的 lane 只会白占一个调度器）。
 * 两边的差集都会在加载期点名报出来。因此下游新增 lane 时必须同时做两件事：
 * {@link ActorLane#define} 登记 + 配置里加一段 {@code <Lane>}。
 *
 * <h2>为什么窗口在 lane 上、cap 在类型上</h2>
 * 窗口是「同时执行消息数上限」，一个 lane 一个窗口就是 lane 级的并发闸门；
 * cap 是「单个热点类型在该 lane 内的并发上限」，防止一个类型吃满窗口。
 * 两者不是同一件事，所以不共用同一个键名（旧配置里两个不同的东西都叫
 * {@code maxConcurrentTasks}，这是最大的命名坑）。
 *
 * <h2>校验（全部在加载期快速失败）</h2>
 * <ul>
 *   <li>lane 名未知、缺该 lane 的配置、{@code window} 与 {@code windowFactor} 二选一被破坏
 *       —— 解析期失败；</li>
 *   <li>{@code Σ(有 cap 的类型) > 该 lane 的窗口} —— 登记期失败（见 {@code TypeRegistry}）；</li>
 *   <li>{@code <Type name>} 没有对应类型 —— 启动后首次汇总失败（见 {@code TypeRegistry}）。</li>
 * </ul>
 *
 * <h2>职责边界</h2>
 * 本类只保留不可变的配置模型与访问器；XML → 模型在 {@link ActorRuntimeConfigParser}。
 * 默认值与哨兵值留在本类的 {@code SharedConfig}（解析器与模型共用同一份，复制必然漂移）。
 */
public final class ActorRuntimeConfig {
    /**
     * lane 节点名。每个已登记 lane 一个，{@code name} 必须是 {@link ActorLane} 已登记的名字。
     */
    static final String LANE_ELEMENT = "Lane";

    /**
     * 类型 cap 节点名。只允许 {@code name} / {@code cap} 两个属性；
     * {@code lane} <b>不允许</b>出现在配置里（lane 只能由代码声明）。
     */
    static final String TYPE_ELEMENT = "Type";

    /**
     * 默认生命周期策略的属性名（{@code lifecycle}），取值是
     * {@link ActorLifecyclePreset} 的枚举名（例如 {@code IDLE_30_MIN}）。
     */
    static final String LIFECYCLE_ATTR = "lifecycle";

    /**
     * 中央 ready 队列容量。有界值：它是跨 actor 待调度队列的背压闸门。
     */
    private final int readyQueueCapacity;

    /**
     * lane → 该 lane 的容量与策略。<b>必须与 {@link ActorLane#registered()} 一一对应</b>：
     * 少一个（窗口 0、消息永久阻塞）或多一个（白占一个调度器）都在加载期失败。
     */
    private final Map<ActorLane, LaneConfig> lanes;

    /**
     * 类型名 → 显式声明的 cap。只含 {@code <Type cap>}；没有 cap 的类型不在这里。
     */
    private final Map<String, Integer> typeCaps;

    ActorRuntimeConfig(
            int readyQueueCapacity,
            Map<ActorLane, LaneConfig> lanes,
            Map<String, Integer> typeCaps
    ) {
        this.readyQueueCapacity = Math.max(1, readyQueueCapacity);
        // 用 LinkedHashMap 而不是 EnumMap：lane 不再是 enum（见 ActorLane 的登记表），
        // 保留声明顺序便于报告与配置文件逐行对照。
        this.lanes = Collections.unmodifiableMap(new LinkedHashMap<>(lanes));
        // 保留声明顺序：报告/日志按 XML 里的顺序展示，便于与配置文件对照。
        this.typeCaps = Collections.unmodifiableMap(new LinkedHashMap<>(typeCaps));
    }

    public static ActorRuntimeConfig getInstance() {
        return SharedConfig.INSTANCE;
    }

    /**
     * 依据 lane 配置取默认生命周期策略。它是「配置 → 策略」的唯一入口。
     * <p>
     * 配置里写的是 {@link ActorLifecyclePreset} 的枚举名，加载期已解析成策略对象，
     * 这里只是取值 —— 「名字不认识怎么办」只在加载期判一次。
     */
    public static ActorLifecyclePolicy resolveLifecyclePolicy(LaneConfig laneConfig) {
        return laneConfig.defaultLifecyclePolicy();
    }

    private static ActorRuntimeConfig loadFromXml() {
        try {
            logConfigSources(SharedConfig.CONFIG_RESOURCE_PATH);
            InputStream inputStream = openConfigStream(SharedConfig.CONFIG_RESOURCE_PATH);
            if (inputStream == null) {
                throw new IllegalStateException("Actor runtime config not found: " + SharedConfig.CONFIG_RESOURCE_PATH);
            }
            try (InputStream in = inputStream) {
                return ActorRuntimeConfigParser.parse(in);
            }
        } catch (Exception e) {
            ActorLog.defaultLog.error("<ActorRuntimeConfig> load config failed, resource={}", SharedConfig.CONFIG_RESOURCE_PATH, e);
            throw new IllegalStateException("Failed to load actor runtime config: " + SharedConfig.CONFIG_RESOURCE_PATH, e);
        }
    }

    /**
     * 打开 classpath 上的配置文件。
     * <p>
     * 优先用线程上下文类加载器（消费方常用它注入自己的资源根），但它<b>可能为 null</b>
     * （某些框架自建线程池时没设置上下文 CL）。为 null 时回退到本类的类加载器 ——
     * 否则会在启动期抛 NPE，而 NPE 的报错完全指不到「配置文件没找到」。
     */
    private static InputStream openConfigStream(String resource) {
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        InputStream stream = contextLoader == null ? null : contextLoader.getResourceAsStream(resource);
        if (stream != null) {
            return stream;
        }
        return ActorRuntimeConfig.class.getClassLoader().getResourceAsStream(resource);
    }

    /**
     * 打印 classpath 上同名配置的<b>全部副本</b>，并说明实际生效的是第一份。
     *
     * <p>为什么需要这一步：同名资源在 classpath 上只有一个能生效，选哪个<b>取决于顺序</b>。
     * 本模块自 2026-12-10 起在 {@code src/main/resources} 里自带一份默认值，
     * 消费方再放一份覆盖是正常用法 —— 但「我改的那份到底生效了没」如果只能靠猜，
     * 就会出现改了配置却毫无变化的静默失效。这里把它变成启动日志里的一行事实。
     *
     * <p>找不到任何副本时<b>不在这里报错</b>：紧接着的 {@code openConfigStream} 会抛
     * 「config not found」，那条消息更直接。这里只负责「有多份时点名」。
     */
    private static void logConfigSources(String resource) {
        try {
            ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
            ClassLoader loader = contextLoader != null ? contextLoader : ActorRuntimeConfig.class.getClassLoader();
            Enumeration<URL> urls = loader.getResources(resource);
            List<String> found = new ArrayList<>();
            while (urls.hasMoreElements()) {
                found.add(urls.nextElement().toString());
            }
            if (found.isEmpty()) {
                return;
            }
            if (found.size() == 1) {
                ActorLog.defaultLog.info("<ActorRuntimeConfig> config source: {}", found.get(0));
                return;
            }
            // 多于一份：不失败（消费方覆盖模块默认值是合法用法），但必须点名，
            // 否则「改了其中一份却没生效」会被误判成代码没生效。
            ActorLog.defaultLog.warn(
                    "<ActorRuntimeConfig> classpath 上有 {} 份 {}，实际生效的是第一份，其余被遮蔽：{}",
                    found.size(), resource, found);
        } catch (Exception e) {
            // 枚举失败不影响加载（getResourceAsStream 仍可用），但要说出来，不静默吞。
            ActorLog.defaultLog.warn("<ActorRuntimeConfig> 枚举 {} 的副本失败：{}", resource, e.toString());
        }
    }

    /**
     * 解析一份配置 XML（用例也走这里）。实现见 {@link ActorRuntimeConfigParser}。
     * <p>
     * 校验一律快速失败、不静默兜底：带着「以为配了其实没生效」的配置启动，
     * 排查成本远高于启动时报错。
     *
     * @param inputStream 配置 XML 流（本方法不关闭它，由调用方负责）
     * @throws Exception XML 解析失败或语义校验不通过时
     */
    static ActorRuntimeConfig parse(InputStream inputStream) throws Exception {
        return ActorRuntimeConfigParser.parse(inputStream);
    }

    /**
     * 校验窗口推导倍数（门面）。实现见 {@link ActorRuntimeConfigParser#validateWindowFactor(int)}。
     */
    static void validateWindowFactor(int windowFactor) {
        ActorRuntimeConfigParser.validateWindowFactor(windowFactor);
    }

    public int readyQueueCapacity() {
        return readyQueueCapacity;
    }

    /**
     * 某个 lane 实际生效的窗口（同时执行消息数上限）。
     * <p>
     * 显式 {@code window} 逐字生效；{@code windowFactor} 按
     * {@code availableProcessors × factor} 推导。两条路径都走
     * {@link ActorRuntimeFactory#resolveWindow}，保证「校验用的窗口」与
     * 「runtime 实际使用的窗口」同源 —— 两处各算一遍必然漂移。
     *
     * @throws IllegalStateException lane 未配置（正常不会发生：解析期要求配置与已登记 lane 一一对应）
     */
    public int laneWindow(ActorLane lane) {
        return Math.max(1, ActorRuntimeFactory.resolveWindow(
                laneConfig(lane),
                Runtime.getRuntime().availableProcessors()
        ));
    }

    /**
     * 某个 lane 的强类型配置段。调用方拿到强类型对象，而不是去翻 Map。
     */
    public LaneConfig laneConfig(ActorLane lane) {
        LaneConfig config = lane == null ? null : lanes.get(lane);
        if (config == null) {
            throw new IllegalStateException("actor lane not configured: " + lane + ", configured=" + lanes.keySet());
        }
        return config;
    }

    /**
     * 某个 lane 下单个 actor 邮箱的默认容量。
     */
    public int mailboxCapacity(ActorLane lane) {
        return laneConfig(lane).mailboxCapacity();
    }

    /**
     * 某个类型的显式 cap。未声明时返回空 —— <b>空不等于 0</b>：它表示「共享 lane 窗口」，
     * 而不是「额度为 0、消息永久阻塞」。
     */
    public OptionalInt typeCap(String actorType) {
        Integer cap = actorType == null ? null : typeCaps.get(actorType);
        return cap == null ? OptionalInt.empty() : OptionalInt.of(cap);
    }

    /**
     * 某类型 cap 的来源说明：{@code config(<Type>)} 表示被配置覆盖，{@code lane} 表示共享 lane 窗口。
     * <p>
     * 单独要一个方法，是因为报告里必须能区分「这个类型特意限流」与「它只是没配 cap」。
     */
    public String typePermitSource(String actorType) {
        return actorType != null && typeCaps.containsKey(actorType) ? "config(<Type>)" : "lane";
    }

    /**
     * 按类型的 cap 覆盖表（只读，保留 XML 声明顺序）。
     */
    public Map<String, Integer> typePermitOverrides() {
        return typeCaps;
    }

    /**
     * 配置里声明了 cap 的全部类型名。启动后与已登记类型做差集，
     * 找出「配了 {@code <Type>} 但没有对应类型」的笔误。
     */
    public Set<String> configuredTypes() {
        return typeCaps.keySet();
    }

    /**
     * 全局静态配置区。默认常量与单例放这里，避免与实例字段混排。
     */
    static final class SharedConfig {
        /**
         * classpath 下的统一配置文件路径。改路径时只改这一处。
         */
        static final String CONFIG_RESOURCE_PATH = "actor/actor_runtime.xml";

        /**
         * 中央 ready 队列默认容量。有界默认值，避免无界排队把内存吃光。
         */
        static final int DEFAULT_READY_QUEUE_CAPACITY = 65_536;

        /**
         * 并发窗口自动推导倍数下限。要求 &gt;= 1：小于 1 会让窗口退化为 0，属于非法配置。
         */
        static final int MIN_WINDOW_FACTOR = 1;

        /**
         * 并发窗口的「自动推导」哨兵值。0 表示由 {@link ActorRuntimeFactory} 按核数推导。
         */
        static final int AUTO_MAX_CONCURRENT_TASKS = 0;

        /**
         * 逐 lane 窗口推导参数的「继承」哨兵值。0 表示沿用代码默认下界。
         */
        static final int INHERIT_WINDOW_FACTOR = 0;

        /**
         * 单个 actor 每次调度的默认时间片。兜底值，避免配置缺省时退化成「一次跑完」。
         */
        static final int DEFAULT_MAX_MESSAGES_PER_SCHEDULE = 64;

        /**
         * 默认邮箱容量。lane 没写 {@code mailboxCapacity} 时用它。
         */
        static final int DEFAULT_MAILBOX_CAPACITY = 2048;

        /**
         * 默认生命周期策略。{@code lifecycle} 属性缺省时用它。
         */
        static final ActorLifecyclePolicy DEFAULT_LIFECYCLE = ActorRuntimeDefaults.LIFECYCLE_POLICY;

        /**
         * 邮箱回收线程扫描周期默认值。&lt;=0 表示让工厂按策略/兜底值决定。
         */
        static final long DEFAULT_MAILBOX_RECYCLER_CHECK_MS = -1L;

        /**
         * 回收触发预设默认值。{@code recycleTrigger} 缺省时用它。
         */
        static final ActorRecycleTriggerPreset DEFAULT_RECYCLE_TRIGGER_PRESET = ActorRecycleTriggerPreset.HYBRID_INTERVAL_AND_COUNT;

        /**
         * 数量触发默认阈值。0 表示关闭这条通道，而不是用负数。
         */
        static final int DEFAULT_RECYCLE_COUNT_TRIGGER_THRESHOLD = 0;

        /**
         * 数量触发默认最小增长量。要求 &gt;= 1：否则每次新建 actor 都会触发一次扫描。
         */
        static final int DEFAULT_RECYCLE_COUNT_TRIGGER_MIN_GROWTH = 128;

        /**
         * 数量触发默认冷却时间（毫秒）。防止「持续新建 actor 时不停扫描」。
         */
        static final long DEFAULT_RECYCLE_COUNT_TRIGGER_COOLDOWN_MS = 120_000L;

        /**
         * 压力触发默认并发许可使用率阈值（百分比）。
         */
        static final int DEFAULT_RECYCLE_PRESSURE_PERMIT_USAGE_PERCENT = 90;

        /**
         * 压力触发默认 ready 队列占用率阈值（百分比）。
         */
        static final int DEFAULT_RECYCLE_PRESSURE_READY_QUEUE_USAGE_PERCENT = 80;

        /**
         * 压力触发默认冷却时间（毫秒）。避免高压期间每来一条消息就扫一次。
         */
        static final long DEFAULT_RECYCLE_PRESSURE_TRIGGER_COOLDOWN_MS = 10_000L;

        /**
         * 进程内单例。只在启动时加载一次，运行期只读 —— 改配置必须重启。
         */
        private static final ActorRuntimeConfig INSTANCE = loadFromXml();
    }

    /**
     * 单个 lane 的强类型配置。加载期的解析结果收成不可变对象。
     * <p>
     * 只保存数值配置，不使用策略字符串。
     * lifecycle 与 trigger 分离：
     * <ul>
     *   <li>lifecycle：「是否可回收」；</li>
     *   <li>recycleTrigger：「何时发起扫描」（枚举名）；</li>
     *   <li>recyclePressure* / recycleCount*：触发策略参数。</li>
     * </ul>
     */
    public static final class LaneConfig {
        /**
         * lane 并发上限（显式 {@code window}）。&lt;= 0 表示「未显式配置」，
         * 由 {@link ActorRuntimeFactory} 按 {@code windowFactor} 与核数推导；
         * 因此这里不做下限保护，避免把「自动」误改成 1。
         */
        private final int maxConcurrentTasks;
        /**
         * lane 窗口推导倍数。0 表示该 lane 没有 factor（必须配显式 window）。
         */
        private final int windowFactor;
        /**
         * 逐 lane 自动推导下界覆盖。0 表示沿用 {@link ActorRuntimeDefaults#MIN_AUTO_WINDOW_FACTOR}。
         */
        private final int minWindowFactor;
        /**
         * 单 actor 单次调度时间片上限。让热点 actor 不能长时间霸占窗口名额。
         */
        private final int maxMessagesPerSchedule;
        /**
         * 单 actor 邮箱容量上限。背压：满了就拒绝提交，而不是无限排队。
         */
        private final int mailboxCapacity;
        /**
         * lane 默认生命周期策略。
         */
        private final ActorLifecyclePolicy defaultLifecyclePolicy;
        private final long mailboxRecyclerCheckMs;
        private final ActorRecycleTriggerPreset recycleTriggerPreset;
        private final int recycleCountTriggerThreshold;
        private final int recycleCountTriggerMinGrowth;
        private final long recycleCountTriggerCooldownMs;
        private final int recyclePressurePermitUsagePercent;
        private final int recyclePressureReadyQueueUsagePercent;
        private final long recyclePressureTriggerCooldownMs;

        LaneConfig(
                int maxConcurrentTasks,
                int windowFactor,
                int minWindowFactor,
                int maxMessagesPerSchedule,
                int mailboxCapacity,
                ActorLifecyclePolicy defaultLifecyclePolicy,
                long mailboxRecyclerCheckMs,
                ActorRecycleTriggerPreset recycleTriggerPreset,
                int recycleCountTriggerThreshold,
                int recycleCountTriggerMinGrowth,
                long recycleCountTriggerCooldownMs,
                int recyclePressurePermitUsagePercent,
                int recyclePressureReadyQueueUsagePercent,
                long recyclePressureTriggerCooldownMs
        ) {
            this.maxConcurrentTasks = maxConcurrentTasks;
            // 0 表示「继承/未配置」、不做下限保护；>0 时已在加载期校验 >= 1。
            this.windowFactor = Math.max(0, windowFactor);
            this.minWindowFactor = Math.max(0, minWindowFactor);
            this.maxMessagesPerSchedule = Math.max(1, maxMessagesPerSchedule);
            this.mailboxCapacity = Math.max(1, mailboxCapacity);
            this.defaultLifecyclePolicy = defaultLifecyclePolicy;
            this.mailboxRecyclerCheckMs = mailboxRecyclerCheckMs;
            this.recycleTriggerPreset = recycleTriggerPreset;
            this.recycleCountTriggerThreshold = Math.max(0, recycleCountTriggerThreshold);
            this.recycleCountTriggerMinGrowth = Math.max(1, recycleCountTriggerMinGrowth);
            this.recycleCountTriggerCooldownMs = Math.max(1_000L, recycleCountTriggerCooldownMs);
            this.recyclePressurePermitUsagePercent = clampPercent(recyclePressurePermitUsagePercent);
            this.recyclePressureReadyQueueUsagePercent = clampPercent(recyclePressureReadyQueueUsagePercent);
            this.recyclePressureTriggerCooldownMs = Math.max(1_000L, recyclePressureTriggerCooldownMs);
        }

        /**
         * 百分比参数约束到 [0,100]。加载期就钳住，避免运行期出现负阈值。
         */
        private static int clampPercent(int percent) {
            if (percent < 0) {
                return 0;
            }
            return Math.min(percent, 100);
        }

        /**
         * lane 并发窗口配置值。&lt;= 0 表示按 {@code windowFactor} 自动推导。
         */
        public int maxConcurrentTasks() {
            return maxConcurrentTasks;
        }

        /**
         * 本 lane 的窗口推导倍数。0 表示没有 factor。
         */
        public int windowFactorOverride() {
            return windowFactor;
        }

        /**
         * 本 lane 的自动推导下界覆盖。0 表示继承
         * {@link ActorRuntimeDefaults#MIN_AUTO_WINDOW_FACTOR}。
         */
        public int minWindowFactorOverride() {
            return minWindowFactor;
        }

        public int maxMessagesPerSchedule() {
            return maxMessagesPerSchedule;
        }

        public int mailboxCapacity() {
            return mailboxCapacity;
        }

        public ActorLifecyclePolicy defaultLifecyclePolicy() {
            return defaultLifecyclePolicy;
        }

        public long mailboxRecyclerCheckMs() {
            return mailboxRecyclerCheckMs;
        }

        public ActorRecycleTriggerPreset recycleTriggerPreset() {
            return recycleTriggerPreset;
        }

        public int recycleCountTriggerThreshold() {
            return recycleCountTriggerThreshold;
        }

        public int recycleCountTriggerMinGrowth() {
            return recycleCountTriggerMinGrowth;
        }

        public long recycleCountTriggerCooldownMs() {
            return recycleCountTriggerCooldownMs;
        }

        public int recyclePressurePermitUsagePercent() {
            return recyclePressurePermitUsagePercent;
        }

        public int recyclePressureReadyQueueUsagePercent() {
            return recyclePressureReadyQueueUsagePercent;
        }

        public long recyclePressureTriggerCooldownMs() {
            return recyclePressureTriggerCooldownMs;
        }
    }
}
