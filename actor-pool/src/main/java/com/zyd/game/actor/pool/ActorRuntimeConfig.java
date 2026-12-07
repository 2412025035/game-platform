package com.zyd.game.actor.pool;

import com.zyd.game.actor.pool.internal.ActorManager;
import com.zyd.game.actor.pool.internal.ActorRuntimeDefaults;
import com.zyd.game.actor.pool.internal.ActorRuntimeFactory;

import java.io.InputStream;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Actor 运行时配置中心。
 * <p>
 * 配置文件：classpath 下的 {@code actor-pool/actor_runtime.xml}，结构为
 * {@code <Common>} + {@code <Global>} + {@code <Sworn>} + 可选的 {@code <Module>}：
 * - {@code Common}：跨档位共用项（ready 队列容量、模块额度默认值、窗口推导倍数，
 *   以及<b>线程池版独有</b>的 {@code sharedWorkerPoolSize} / {@code sharedWorkerQueueCapacity}）；
 * - {@code Global} / {@code Sworn}：各档位独立的并发/邮箱/生命周期/回收触发参数；
 * - {@code Module}（可选，可多个）：<b>按模块覆盖并发额度</b>，例如
 *   {@code <Module name="sworn_user" maxConcurrentTasks="96"/>}。
 *   没写覆盖的模块继续用 {@code Common.moduleMaxConcurrentTasks}。
 * <p>
 * 为什么需要 {@code <Module>}：{@code Common.moduleMaxConcurrentTasks} 是<b>所有模块共用的一个值</b>
 * （本机服长期是 128，三个模块一律 128），而模块之间的服务时长与到达率可以差一个数量级
 * —— 积分账（每玩家高频、每条极短）与队伍实体（低频、每条含 DB 往返）需要的额度完全不同。
 * 只给一个全局值时，唯一能做的事就是"把所有人一起调大/调小"，代价是内存与
 * 模块间隔离度（额度越大，单模块越可能占满窗口）。
 * <p>
 * <b>覆盖值只在模块以"按配置解析"声明额度时生效</b>：模块构造器传
 * {@link ModuleActorEntry#MODULE_PERMIT_FROM_CONFIG} 才读这里；模块在代码里写了显式数字时，
 * 显式数字优先（这是有意的：代码里写死的数字是"我知道这个模块要多少"的声明，
 * 不该被配置悄悄改掉，否则排查时会出现"配置改了但没生效"的幽灵）。
 * <p>
 * 加载与校验规则：
 * - 启动时加载一次，运行期只读；不读取 JVM 系统属性；
 * - 缺失关键节点、数值无法解析、或语义非法（如 {@code windowFactor < 1}、
 * {@code <Module>} 缺 {@code name} 或额度 &lt; 1、
 * 同名模块重复声明）都在加载期直接失败，不使用错误配置继续运行；
 * - 并发窗口 {@code maxConcurrentTasks} 为 {@code 0} / 不填时表示“按核数自动推导”，
 * 因此该字段不做下限保护（见 {@link ActorRuntimeFactory#resolveMaxConcurrentTasks}）。
 * <p>
 * <b>模块额度与窗口的关系</b>（2026-09-21 改）：模块额度<b>逐字生效</b>，
 * 不再被窗口按分母收敛；取而代之的是 {@link ActorManager#modulePermit} 里的
 * <b>预算校验</b>：同一档位上 {@code Σ(各模块额度) <= 窗口}，否则登记期直接抛异常。
 * 这条校验取代了原来的 {@code moduleWindowDivisor} —— 见该方法注释里的四点理由。
 * <p>
 * <b>本包（线程池版）与虚拟线程版在配置上的唯一差异</b>：多了
 * {@code Common.sharedWorkerPoolSize} / {@code Common.sharedWorkerQueueCapacity}，
 * 并且窗口会被池大小封顶（虚拟线程版窗口可以远大于核数，因为它不占平台线程）。
 * 两处的关系与取值口径见 {@link ActorRuntimeFactory#resolveMaxConcurrentTasks}。
 * <p>
 * <b>本类的职责边界（2026-11-04 拆分）</b>：这里只保留<b>不可变的配置模型与访问器</b>；
 * "XML → 模型"的解析（默认值回退、加载期校验、XXE 加固）搬到了包内可见的
 * {@link ActorRuntimeConfigParser}。拆分的判据是"两类代码的读者与调用时机不同"：
 * 解析只在启动期跑一次、读它的人要翻 DOM 细节；模型被运行期反复查询。
 * 默认值与哨兵值仍留在本类的 {@code SharedConfig}（解析器与模型共用同一份，复制必然漂移）。
 */
public final class ActorRuntimeConfig {
    /**
     * 按模块覆盖并发额度的元素名。我允许它出现多次，作为根节点的子元素。
     */
    static final String MODULE_OVERRIDE_ELEMENT = "Module";

    /**
     * 默认生命周期策略的属性名（{@code lifecycle}）。我要求取值是
     * {@link ActorLifecyclePreset} 的<b>枚举名</b>（例如 {@code IDLE_30_MIN}）。
     */
    static final String LIFECYCLE_ATTR = "lifecycle";

    /**
     * 回收触发预设的属性名（{@code recycleTrigger}）。我要求取值是
     * {@link ActorRecycleTriggerPreset} 的<b>枚举名</b>（例如 {@code HYBRID_ALL}）。
     * <p>
     * 这里刻意不用整数编码：编码表要求读配置的人手里有一份对照表，而枚举名自解释，
     * 且改名时编译器能发现漏改（字符串编码改名时不会）。
     */
    static final String RECYCLE_TRIGGER_ATTR = "recycleTrigger";

    /**
     * 中央 ready 队列容量。我给它一个有界值：它是跨 actor 待调度队列的背压闸门。
     */
    private final int readyQueueCapacity;
    /**
     * ModuleActorEntry 默认模块并发许可。我让未在 {@code <Module>} 里覆盖的模块都用它。
     */
    private final int moduleMaxConcurrentTasks;
    /**
     * 按模块的并发额度覆盖（模块名 → 额度）。我用空表表示"全部走默认值"。
     */
    private final Map<String, Integer> modulePermitOverrides;
    /**
     * 并发窗口自动推导倍数。我按 {@code 窗口 = availableProcessors × windowFactor} 算。
     */
    private final int windowFactor;
    /**
     * 全局共享工作线程池大小（平台线程数）。<b>本包（线程池版）独有的旋钮</b>：
     * 它既是"全进程真正并行的 mailbox 数上限"，也是窗口推导的封顶值
     * （见 {@link ActorRuntimeFactory#resolveMaxConcurrentTasks}）。
     * 虚拟线程版没有对应项 —— 那边的"并行度"由 carrier 池（JVM 决定）提供。
     */
    private final int sharedWorkerPoolSize;
    /**
     * 全局共享工作线程池的有界队列容量：队列满且池满时由
     * {@link java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy} 交给提交方
     * （该 runtime 的 dispatcher）执行，所以它决定"dispatcher 被拉去跑业务"的触发频率。
     */
    private final int sharedWorkerQueueCapacity;
    /**
     * Global runtime 配置。我把"没特别指定的模块"都归到这一档。
     */
    private final RuntimeProfileConfig global;
    /**
     * Sworn runtime 配置。我给热点模块单独一档，避免它们与全局抢窗口。
     */
    private final RuntimeProfileConfig sworn;

    ActorRuntimeConfig(
            int readyQueueCapacity,
            int moduleMaxConcurrentTasks,
            Map<String, Integer> modulePermitOverrides,
            int windowFactor,
            int sharedWorkerPoolSize,
            int sharedWorkerQueueCapacity,
            RuntimeProfileConfig global,
            RuntimeProfileConfig sworn
    ) {
        this.readyQueueCapacity = Math.max(1, readyQueueCapacity);
        this.moduleMaxConcurrentTasks = Math.max(1, moduleMaxConcurrentTasks);
        // 我保留声明顺序：报告/日志按 XML 里的顺序展示，便于与配置文件对照。
        this.modulePermitOverrides = Collections.unmodifiableMap(new LinkedHashMap<>(modulePermitOverrides));
        this.windowFactor = Math.max(SharedConfig.MIN_WINDOW_FACTOR, windowFactor);
        this.sharedWorkerPoolSize = Math.max(SharedConfig.MIN_SHARED_WORKER_POOL_SIZE, sharedWorkerPoolSize);
        this.sharedWorkerQueueCapacity = Math.max(1, sharedWorkerQueueCapacity);
        this.global = global;
        this.sworn = sworn;
    }

    public static ActorRuntimeConfig getInstance() {
        return SharedConfig.INSTANCE;
    }

    /**
     * 依据 profile 配置取默认生命周期策略。我把它做成<b>配置 → 策略的唯一入口</b>。
     * <p>
     * 配置里写的是 {@link ActorLifecyclePreset} 的枚举名，加载期就已经解析成策略对象
     * （见 {@link ActorRuntimeConfigParser}），这里只是取值 ——
     * "名字不认识怎么办"只在加载期判一次。
     */
    public static ActorLifecyclePolicy resolveLifecyclePolicy(RuntimeProfileConfig profileConfig) {
        return profileConfig.defaultLifecyclePolicy();
    }

    /**
     * 从 classpath XML 加载配置。我只在类初始化时做一次，之后运行期只读。
     * <p>
     * 若文件缺失或结构错误，直接失败并抛出异常，避免使用错误配置继续运行。
     */
    private static ActorRuntimeConfig loadFromXml() {
        try {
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
     * 否则会在启动期抛 NPE，而报错完全指不到"配置文件没找到"。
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
     * 解析一份配置 XML（用例也走这里）。<b>实现已搬到 {@link ActorRuntimeConfigParser}</b> ——
     * 本类只保留门面，好让"解析入口"仍然只有一个名字可记。
     * <p>
     * 校验一律快速失败、不静默兜底：带着"以为配了其实没生效"的配置启动，排查成本远高于启动时报错。
     *
     * @param inputStream 配置 XML 流（本方法不关闭它，由调用方负责）
     * @throws Exception XML 解析失败或语义校验不通过时
     */
    static ActorRuntimeConfig parse(InputStream inputStream) throws Exception {
        return ActorRuntimeConfigParser.parse(inputStream);
    }

    /**
     * 校验并发窗口推导倍数（门面）。实现见 {@link ActorRuntimeConfigParser#validateWindowFactor(int)}。
     */
    static void validateWindowFactor(int windowFactor) {
        ActorRuntimeConfigParser.validateWindowFactor(windowFactor);
    }

    /**
     * 校验逐档位下界覆盖（门面）。实现见 {@link ActorRuntimeConfigParser#validateMinWindowFactor(int)}。
     */
    static void validateMinWindowFactor(int minWindowFactor) {
        ActorRuntimeConfigParser.validateMinWindowFactor(minWindowFactor);
    }

    /**
     * 校验共享工作线程池大小（门面）。实现见 {@link ActorRuntimeConfigParser#validateSharedWorkerPoolSize(int)}。
     */
    static void validateSharedWorkerPoolSize(int sharedWorkerPoolSize) {
        ActorRuntimeConfigParser.validateSharedWorkerPoolSize(sharedWorkerPoolSize);
    }

    /**
     * 校验共享工作线程池队列容量（门面）。实现见 {@link ActorRuntimeConfigParser#validateSharedWorkerQueueCapacity(int)}。
     */
    static void validateSharedWorkerQueueCapacity(int sharedWorkerQueueCapacity) {
        ActorRuntimeConfigParser.validateSharedWorkerQueueCapacity(sharedWorkerQueueCapacity);
    }

    /**
     * 共享工作线程池大小（平台线程数）。<b>线程池版独有</b>：它是全进程真正并行的 mailbox 数上限，
     * 也是窗口推导的封顶值（见 {@link ActorRuntimeFactory#resolveMaxConcurrentTasks}）——
     * 调用方据此判断"窗口还能不能更大"。
     */
    public int sharedWorkerPoolSize() {
        return sharedWorkerPoolSize;
    }

    /**
     * 共享工作线程池的有界队列容量：队列满且池满时由 {@code CallerRunsPolicy}
     * 交给提交方（该 runtime 的 dispatcher）执行。
     */
    public int sharedWorkerQueueCapacity() {
        return sharedWorkerQueueCapacity;
    }

    public int readyQueueCapacity() {
        return readyQueueCapacity;
    }

    /**
     * 模块入口默认并发许可。我让没单独覆盖的模块用它，而不是各自猜一个数。
     */
    public int moduleMaxConcurrentTasks() {
        return moduleMaxConcurrentTasks;
    }

    /**
     * 某个模块的并发额度。我按<b>先看 {@code <Module>} 覆盖、再看 {@code Common} 默认值</b>的顺序取。
     * <p>
     * 这是"按模块分配资源"的读入口。<b>返回的值会逐字生效</b>（2026-09-21 改）——
     * 不再被窗口按分母收敛。取而代之的是 {@link ActorManager#modulePermit(String, int)}
     * 里的预算校验：同一档位 {@code Σ(额度) <= 窗口}，否则登记期直接失败。
     *
     * @param module 模块名（与 {@code ModuleActorEntry} 登记的一致）
     */
    public int moduleMaxConcurrentTasks(String module) {
        Integer override = module == null ? null : modulePermitOverrides.get(module);
        return override != null ? override : moduleMaxConcurrentTasks;
    }

    /**
     * 某模块额度的来源说明。我要求能回答"这个数是覆盖来的还是默认来的"，否则调参时说不清。
     * <p>
     * 单独要一个方法是刻意的：报告里必须能区分"这个模块 128 是特意配的"与
     * "它只是没配、跟着默认值走" —— 后者才是"还没调过"的信号。
     *
     * @return {@code "override(<Module>)"} 或 {@code "default(Common)"}
     */
    public String modulePermitSource(String module) {
        return module != null && modulePermitOverrides.containsKey(module)
                ? "override(<Module>)"
                : "default(Common)";
    }

    /**
     * 按模块的额度覆盖表。我让它只读并保留 XML 里的声明顺序，便于与配置文件对照。
     */
    public Map<String, Integer> modulePermitOverrides() {
        return modulePermitOverrides;
    }

    /**
     * 并发窗口自动推导倍数。我按 {@code 窗口 = availableProcessors × windowFactor} 算，与配置里的同名项一致。
     * <p>
     * 仅在档位配置的 {@code maxConcurrentTasks <= 0}（未显式指定）时生效。
     */
    public int windowFactor() {
        return windowFactor;
    }

    /**
     * 按配置档位解析单 actor 邮箱默认容量。我让 ModuleActorEntry 默认走这条。
     */
    public int mailboxCapacity(ActorRuntimeProfile profile) {
        return profileConfig(profile).mailboxCapacity();
    }

    /**
     * 按配置档位取强类型配置段。我要求调用方拿到强类型对象，而不是去翻 Map。
     */
    public RuntimeProfileConfig profileConfig(ActorRuntimeProfile profile) {
        return switch (profile) {
            case GLOBAL -> global;
            case SWORN -> sworn;
        };
    }

    /**
     * 全局静态配置区。我把默认常量与单例放这里，避免与实例字段混排。
     */
    static final class SharedConfig {
        /**
         * classpath 下的统一配置文件路径。我把它写成常量：改路径时只改这一处。
         */
        static final String CONFIG_RESOURCE_PATH = "actor-pool/actor_runtime.xml";

        /**
         * 中央 ready 队列默认容量。我给它一个有界默认值，避免无界排队把内存吃光。
         */
        static final int DEFAULT_READY_QUEUE_CAPACITY = 65_536;
        /**
         * 模块入口默认并发许可。我按"没覆盖就用它"来定，不让每个模块自己猜。
         */
        static final int DEFAULT_MODULE_MAX_CONCURRENT_TASKS = 64;

        /**
         * 并发窗口自动推导倍数默认值。我按核数乘倍数推导，缺省时用这个倍数。
         */
        static final int DEFAULT_WINDOW_FACTOR = 2;
        /**
         * 并发窗口自动推导倍数下限。我要求 >= 1：小于 1 会让窗口退化为 0，属于非法配置。
         */
        static final int MIN_WINDOW_FACTOR = 1;

        /**
         * 全局共享工作线程池默认大小（平台线程数）。我按 IO 型业务的目标并发 mailbox 数来定这个默认值。
         * <p>
         * 这是线程池版的"总量上限"默认值。取值口径：IO 型业务下它就是
         * {@code 目标并发 mailbox 数}，与虚拟线程版可以配到上千不同 ——
         * 每个平台线程有固定栈开销，且池是<b>全进程共享</b>的。
         */
        static final int DEFAULT_SHARED_WORKER_POOL_SIZE = 8;
        /**
         * 全局共享工作线程池队列默认容量。我给它一个有界值：队列满了就走 CallerRunsPolicy。
         */
        static final int DEFAULT_SHARED_WORKER_QUEUE_CAPACITY = 256;
        /**
         * 共享工作线程池大小下限。我要求 >= 1：小于 1 会让所有 mailbox 都无法执行。
         */
        static final int MIN_SHARED_WORKER_POOL_SIZE = 1;

        /**
         * 并发窗口的"自动推导"哨兵值。我用 0 表示"由 ActorRuntimeFactory 按核数推导"。
         */
        static final int AUTO_MAX_CONCURRENT_TASKS = 0;
        /**
         * 逐档位窗口推导参数的"继承"哨兵值。我用 0/不填表示沿用 {@code Common} 与代码默认下界。
         */
        static final int INHERIT_WINDOW_FACTOR = 0;
        /**
         * 单个 actor 每次调度的默认时间片。我留一个兜底值，避免配置缺省时退化成"一次跑完"。
         */
        static final int DEFAULT_MAX_MESSAGES_PER_SCHEDULE = 64;
        /**
         * Global runtime 下单 actor 邮箱默认容量。我留一个兜底值，配置缺省时用它。
         */
        static final int DEFAULT_GLOBAL_MAILBOX_CAPACITY = 2048;
        /**
         * Sworn runtime 下单 actor 邮箱默认容量。我给热点档位单独一个兜底值。
         */
        static final int DEFAULT_SWORN_MAILBOX_CAPACITY = 1024;

        /**
         * 默认生命周期策略。我让 {@code lifecycle} 属性缺省时用它。
         */
        static final ActorLifecyclePolicy DEFAULT_LIFECYCLE = ActorRuntimeDefaults.LIFECYCLE_POLICY;
        /**
         * 邮箱回收线程扫描周期默认值。我用 &lt;=0 表示"让工厂按策略/兜底值决定"。
         */
        static final long DEFAULT_MAILBOX_RECYCLER_CHECK_MS = -1L;
        /**
         * 回收触发预设默认值。我取 {@code HYBRID_INTERVAL_AND_COUNT}，{@code recycleTrigger} 缺省时用它。
         */
        static final ActorRecycleTriggerPreset DEFAULT_RECYCLE_TRIGGER_PRESET = ActorRecycleTriggerPreset.HYBRID_INTERVAL_AND_COUNT;
        /**
         * 数量触发默认阈值。我用 0 表示关闭这条通道，而不是用负数。
         */
        static final int DEFAULT_RECYCLE_COUNT_TRIGGER_THRESHOLD = 0;
        /**
         * 数量触发默认最小增长量。我要求它 >= 1：否则每次新建 actor 都会触发一次扫描。
         */
        static final int DEFAULT_RECYCLE_COUNT_TRIGGER_MIN_GROWTH = 128;
        /**
         * 数量触发默认冷却时间（毫秒）。我用它防止"持续新建 actor 时不停扫描"。
         */
        static final long DEFAULT_RECYCLE_COUNT_TRIGGER_COOLDOWN_MS = 120_000L;
        /**
         * 压力触发默认并发许可使用率阈值（百分比）。我按"窗口快满了"来定这个默认值。
         */
        static final int DEFAULT_RECYCLE_PRESSURE_PERMIT_USAGE_PERCENT = 90;
        /**
         * 压力触发默认 ready 队列占用率阈值（百分比）。我按"待调度快堆满"来定它。
         */
        static final int DEFAULT_RECYCLE_PRESSURE_READY_QUEUE_USAGE_PERCENT = 80;
        /**
         * 压力触发默认冷却时间（毫秒）。我用它避免高压期间每来一条消息就扫一次。
         */
        static final long DEFAULT_RECYCLE_PRESSURE_TRIGGER_COOLDOWN_MS = 10_000L;

        /**
         * 进程内单例。我只在启动时加载一次，运行期只读 —— 改配置必须重启。
         */
        private static final ActorRuntimeConfig INSTANCE = loadFromXml();
    }

    /**
     * 单个 runtime profile 的强类型配置。我把加载期的解析结果收成不可变对象。
     * <p>
     * 只保存数值配置，不使用策略字符串。
     * lifecycle 与 trigger 分离：
     * - lifecycle: “是否可回收”；
     * - recycleTrigger: “何时发起扫描”（枚举名）；
     * - recyclePressure* / recycleCount*：触发策略参数。
     */
    public static final class RuntimeProfileConfig {
        /**
         * runtime 并发上限。我按"同时执行 mailbox 数"定义它，不是"线程数"。
         * <p>
         * 值为 &lt;= 0 时表示“未显式配置”，由 ActorRuntimeFactory 按 availableProcessors 推导；
         * 因此这里不做下限保护，避免把“自动”误改成 1。
         */
        private final int maxConcurrentTasks;
        /**
         * 逐档位窗口推导倍数覆盖。我用 0 表示继承 {@code Common.windowFactor}。
         * <p>
         * 为什么需要它：各档位业务的 IO 特征不同（例如热点玩法档位以 DB 往返为主，
         * 另一个档位以本地计算为主），共用一个倍数会逼着某一方按绝对值写死窗口，
         * 而写死又失去了"换机器自动适配"。有了逐档位倍数，两边都能保持自动推导。
         */
        private final int windowFactor;
        /**
         * 逐档位自动推导下界覆盖。我用 0 表示继承 {@link ActorRuntimeDefaults#MIN_AUTO_WINDOW_FACTOR}。
         * <p>
         * 只在"自动推导"路径生效，且始终取 {@code max(windowFactor, minWindowFactor)}：
         * 想把某个档位压成"窗口 = 核数"（CPU 密集型），必须<b>同时</b>把两者都设为 1 ——
         * 只改 windowFactor 会被继承来的下界抬回去，这是刻意保留的显式语义（不做隐式联动）。
         */
        private final int minWindowFactor;
        /**
         * 单 actor 单次调度时间片上限。我加它是为了让热点 actor 不能长时间霸占窗口名额。
         */
        private final int maxMessagesPerSchedule;
        /**
         * 单 actor 邮箱容量上限。我加它是为了背压：满了就拒绝提交，而不是无限排队。
         */
        private final int mailboxCapacity;
        /**
         * 档位默认生命周期策略。我要求 {@code lifecycle} 属性取值是
         * {@link ActorLifecyclePreset} 的枚举名；加载期已解析成策略对象）。
         */
        private final ActorLifecyclePolicy defaultLifecyclePolicy;
        /**
         * 回收线程扫描周期（毫秒）。我用 &lt;=0 表示走工厂回退逻辑。
         */
        private final long mailboxRecyclerCheckMs;
        /**
         * 回收触发预设。我要求（{@code recycleTrigger} 属性，取值是 {@link ActorRecycleTriggerPreset} 的枚举名；
         * 加载期已解析成枚举）。
         */
        private final ActorRecycleTriggerPreset recycleTriggerPreset;
        /**
         * 数量触发阈值。我用 0 表示关闭该触发通道。
         */
        private final int recycleCountTriggerThreshold;
        /**
         * 数量触发最小增长量。我要求 >= 1，否则每新建一个 actor 都会触发扫描。
         */
        private final int recycleCountTriggerMinGrowth;
        /**
         * 数量触发冷却时间（毫秒）。我用它防止持续新建 actor 时的扫描频率。
         */
        private final long recycleCountTriggerCooldownMs;
        /**
         * 压力触发：并发许可使用率阈值。我把它约束在 0-100。
         */
        private final int recyclePressurePermitUsagePercent;
        /**
         * 压力触发：ready 队列占用率阈值。我同样约束在 0-100。
         */
        private final int recyclePressureReadyQueueUsagePercent;
        /**
         * 压力触发冷却时间（毫秒）。我避免高压期间每条消息都触发一次扫描。
         */
        private final long recyclePressureTriggerCooldownMs;

        RuntimeProfileConfig(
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
            // 我用 0 表示"继承上层"、不做下限保护；>0 时已在加载期校验 >= 1。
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
         * 百分比参数约束到 [0,100]。我在加载期就钳住，避免运行期出现负阈值。
         */
        private static int clampPercent(int percent) {
            if (percent < 0) {
                return 0;
            }
            return Math.min(percent, 100);
        }

        /**
         * runtime 并发窗口配置值。我用 &lt;= 0 表示自动推导（见 ActorRuntimeFactory）。
         */
        public int maxConcurrentTasks() {
            return maxConcurrentTasks;
        }

        /**
         * 本档位的窗口推导倍数覆盖。我用 0 表示继承 {@code Common.windowFactor}。
         */
        public int windowFactorOverride() {
            return windowFactor;
        }

        /**
         * 本档位的自动推导下界覆盖。我用 0 表示继承 {@link ActorRuntimeDefaults#MIN_AUTO_WINDOW_FACTOR}。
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
