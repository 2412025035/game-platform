package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ActorRuntimeDefaults;
import com.zyd.game.actor.pool.internal.ActorRuntimeFactory;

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
 * 配置文件：classpath 下的 {@code actor-pool/actor_runtime.xml}，结构为
 * {@code <Common>} + <b>每个已登记 lane 一个</b> {@code <Lane>} + 可选的 {@code <Type>}。
 *
 * <h2>本包（线程池版）与虚拟线程版的配置差异</h2>
 * 多两个 {@code Common} 键：{@code sharedWorkerPoolSize} / {@code sharedWorkerQueueCapacity}。
 * 它们既是「全进程真正并行的 mailbox 上限」，也是窗口推导的封顶值
 * （见 {@link ActorRuntimeFactory#resolveMaxConcurrentTasks}）。
 * 虚拟线程版没有这两个键 —— 那边的并行度由 carrier 池提供。
 *
 * <h2>为什么窗口在 lane 上、cap 在类型上</h2>
 * 窗口是「同时执行消息数上限」，一个 lane 一个窗口就是 lane 级的并发闸门；
 * cap 是「单个热点类型在该 lane 内的并发上限」。两者不是同一件事。
 *
 * <h2>校验（全部在加载期快速失败）</h2>
 * <ul>
 *   <li>lane 名未知、缺 {@code <Lane>}、{@code window} 与 {@code windowFactor} 二选一被破坏
 *       —— 解析期失败；</li>
 *   <li>池大小 / 队列容量 &lt; 1 —— 解析期失败；</li>
 *   <li>{@code Σ(有 cap 的类型) > 该 lane 的窗口} —— 登记期失败；</li>
 *   <li>{@code <Type name>} 没有对应类型 —— 启动后首次汇总失败。</li>
 * </ul>
 */
public final class ActorRuntimeConfig {
    /**
     * lane 节点名。每个 lane 一个，{@code name} 必须是 {@link ActorLane} 的枚举名。
     */
    static final String LANE_ELEMENT = "Lane";

    /**
     * 类型 cap 节点名。只允许 {@code name} / {@code cap} 两个属性。
     */
    static final String TYPE_ELEMENT = "Type";

    /**
     * 默认生命周期策略的属性名（{@code lifecycle}）。
     */
    static final String LIFECYCLE_ATTR = "lifecycle";

    /**
     * 中央 ready 队列容量。有界值：它是跨 actor 待调度队列的背压闸门。
     */
    private final int readyQueueCapacity;

    /**
     * 全局共享工作线程池大小（平台线程数）。<b>线程池版独有</b>：
     * 它既是「全进程真正并行的 mailbox 数上限」，也是窗口推导的封顶值。
     */
    private final int sharedWorkerPoolSize;

    /**
     * 全局共享工作线程池的有界队列容量。队列满且池满时由 CallerRunsPolicy 交给提交方执行。
     */
    private final int sharedWorkerQueueCapacity;

    /**
     * lane → 该 lane 的容量与策略。<b>必须与 {@link ActorLane#registered()} 一一对应</b>：
     * 少一个（窗口 0、消息永久阻塞）或多一个（白占一个调度器）都在加载期失败。
     */
    private final Map<ActorLane, LaneConfig> lanes;

    /**
     * 类型名 → 显式声明的 cap。
     */
    private final Map<String, Integer> typeCaps;

    ActorRuntimeConfig(
            int readyQueueCapacity,
            int sharedWorkerPoolSize,
            int sharedWorkerQueueCapacity,
            Map<ActorLane, LaneConfig> lanes,
            Map<String, Integer> typeCaps
    ) {
        this.readyQueueCapacity = Math.max(1, readyQueueCapacity);
        this.sharedWorkerPoolSize = Math.max(SharedConfig.MIN_SHARED_WORKER_POOL_SIZE, sharedWorkerPoolSize);
        this.sharedWorkerQueueCapacity = Math.max(1, sharedWorkerQueueCapacity);
        // 用 LinkedHashMap 而不是 EnumMap：lane 不再是 enum（见 ActorLane 的登记表），
        // 保留声明顺序便于报告与配置文件逐行对照。
        this.lanes = Collections.unmodifiableMap(new LinkedHashMap<>(lanes));
        this.typeCaps = Collections.unmodifiableMap(new LinkedHashMap<>(typeCaps));
    }

    public static ActorRuntimeConfig getInstance() {
        return SharedConfig.INSTANCE;
    }

    /**
     * 依据 lane 配置取默认生命周期策略。它是「配置 → 策略」的唯一入口。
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
     * 打开 classpath 上的配置文件。优先用线程上下文类加载器，为 null 时回退到本类加载器 ——
     * 否则会在启动期抛 NPE，而报错完全指不到「配置文件没找到」。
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

    /**
     * 校验共享工作线程池大小（门面）。
     */
    static void validateSharedWorkerPoolSize(int sharedWorkerPoolSize) {
        ActorRuntimeConfigParser.validateSharedWorkerPoolSize(sharedWorkerPoolSize);
    }

    /**
     * 校验共享工作线程池队列容量（门面）。
     */
    static void validateSharedWorkerQueueCapacity(int sharedWorkerQueueCapacity) {
        ActorRuntimeConfigParser.validateSharedWorkerQueueCapacity(sharedWorkerQueueCapacity);
    }

    public int readyQueueCapacity() {
        return readyQueueCapacity;
    }

    /**
     * 共享工作线程池大小（平台线程数）。<b>线程池版独有</b>：它也是窗口推导的封顶值。
     */
    public int sharedWorkerPoolSize() {
        return sharedWorkerPoolSize;
    }

    /**
     * 共享工作线程池的有界队列容量。
     */
    public int sharedWorkerQueueCapacity() {
        return sharedWorkerQueueCapacity;
    }

    /**
     * 某个 lane 实际生效的窗口。显式 {@code window} 逐字生效；{@code windowFactor} 按核数推导，
     * 并且被共享工作线程池大小封顶（线程池版）。
     */
    public int laneWindow(ActorLane lane) {
        return Math.max(1, ActorRuntimeFactory.resolveWindow(
                laneConfig(lane),
                Runtime.getRuntime().availableProcessors()
        ));
    }

    /**
     * 某个 lane 的强类型配置段。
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
     * 某个类型的显式 cap。未声明时返回空 —— 空表示「共享 lane 窗口」，不是 0。
     */
    public OptionalInt typeCap(String actorType) {
        Integer cap = actorType == null ? null : typeCaps.get(actorType);
        return cap == null ? OptionalInt.empty() : OptionalInt.of(cap);
    }

    /**
     * 某类型 cap 的来源说明。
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
     * 配置里声明了 cap 的全部类型名。
     */
    public Set<String> configuredTypes() {
        return typeCaps.keySet();
    }

    /**
     * 全局静态配置区。
     */
    static final class SharedConfig {
        /**
         * classpath 下的统一配置文件路径。
         */
        static final String CONFIG_RESOURCE_PATH = "actor-pool/actor_runtime.xml";

        /**
         * 中央 ready 队列默认容量。
         */
        static final int DEFAULT_READY_QUEUE_CAPACITY = 65_536;

        /**
         * 全局共享工作线程池默认大小（平台线程数）。
         * <p>
         * 这是线程池版的「总量上限」默认值：IO 型业务下它就是目标并发 mailbox 数。
         * 每个平台线程有固定栈开销，且池是全进程共享的，所以默认值远小于虚拟线程版。
         */
        static final int DEFAULT_SHARED_WORKER_POOL_SIZE = 8;

        /**
         * 全局共享工作线程池队列默认容量。有界值：队列满了就走 CallerRunsPolicy。
         */
        static final int DEFAULT_SHARED_WORKER_QUEUE_CAPACITY = 256;

        /**
         * 共享工作线程池大小下限。小于 1 会让所有 mailbox 都无法执行。
         */
        static final int MIN_SHARED_WORKER_POOL_SIZE = 1;

        /**
         * 并发窗口自动推导倍数下限。要求 &gt;= 1。
         */
        static final int MIN_WINDOW_FACTOR = 1;

        /**
         * 并发窗口的「自动推导」哨兵值。
         */
        static final int AUTO_MAX_CONCURRENT_TASKS = 0;

        /**
         * 逐 lane 窗口推导参数的「继承」哨兵值。
         */
        static final int INHERIT_WINDOW_FACTOR = 0;

        /**
         * 单个 actor 每次调度的默认时间片。
         */
        static final int DEFAULT_MAX_MESSAGES_PER_SCHEDULE = 64;

        /**
         * 默认邮箱容量。
         */
        static final int DEFAULT_MAILBOX_CAPACITY = 2048;

        /**
         * 默认生命周期策略。
         */
        static final ActorLifecyclePolicy DEFAULT_LIFECYCLE = ActorRuntimeDefaults.LIFECYCLE_POLICY;

        static final long DEFAULT_MAILBOX_RECYCLER_CHECK_MS = -1L;
        static final ActorRecycleTriggerPreset DEFAULT_RECYCLE_TRIGGER_PRESET = ActorRecycleTriggerPreset.HYBRID_INTERVAL_AND_COUNT;
        static final int DEFAULT_RECYCLE_COUNT_TRIGGER_THRESHOLD = 0;
        static final int DEFAULT_RECYCLE_COUNT_TRIGGER_MIN_GROWTH = 128;
        static final long DEFAULT_RECYCLE_COUNT_TRIGGER_COOLDOWN_MS = 120_000L;
        static final int DEFAULT_RECYCLE_PRESSURE_PERMIT_USAGE_PERCENT = 90;
        static final int DEFAULT_RECYCLE_PRESSURE_READY_QUEUE_USAGE_PERCENT = 80;
        static final long DEFAULT_RECYCLE_PRESSURE_TRIGGER_COOLDOWN_MS = 10_000L;

        /**
         * 进程内单例。只在启动时加载一次，运行期只读。
         */
        private static final ActorRuntimeConfig INSTANCE = loadFromXml();
    }

    /**
     * 单个 lane 的强类型配置。
     */
    public static final class LaneConfig {
        private final int maxConcurrentTasks;
        private final int windowFactor;
        private final int minWindowFactor;
        private final int maxMessagesPerSchedule;
        private final int mailboxCapacity;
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

        private static int clampPercent(int percent) {
            if (percent < 0) {
                return 0;
            }
            return Math.min(percent, 100);
        }

        public int maxConcurrentTasks() {
            return maxConcurrentTasks;
        }

        public int windowFactorOverride() {
            return windowFactor;
        }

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
