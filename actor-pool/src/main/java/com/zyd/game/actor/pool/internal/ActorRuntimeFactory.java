package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorLog;
import com.zyd.game.actor.pool.ActorRecycleTriggerPreset;
import com.zyd.game.actor.pool.ActorRuntimeConfig;
import com.zyd.game.actor.pool.ActorRuntimeProfile;

/**
 * ActorRuntime 构建工厂。我让它统一集中读配置并创建 runtime，别处不许自己 new。
 * <p>
 * 这里分别构建两类策略：
 * - 生命周期策略（actor 级）；
 * - 回收触发策略（runtime 级）。
 * <p>
 * 配置来源：classpath 下的 {@code actor-pool/actor_runtime.xml}（见 {@link ActorRuntimeConfig}），
 * 每个档位对应一个节点，参数互不影响。
 * <p>
 * <b>与虚拟线程版的唯一差异</b>：窗口在推导/显式配置之后会被共享工作线程池大小封顶
 * （见 {@link #capToWorkerPool(int, int)}）。虚拟线程版不需要这一步，
 * 因为那边的窗口不占平台线程。
 */
public final class ActorRuntimeFactory {
    /**
     * 进程内配置单例。我只在启动时加载一次，运行期只读 —— 改配置必须重启。
     */
    private static final ActorRuntimeConfig CONFIG = ActorRuntimeConfig.getInstance();
    /**
     * 回收扫描周期兜底值（毫秒）。我留它给"策略没给建议周期"的情况。
     */
    private static final long FALLBACK_MAILBOX_RECYCLER_CHECK_MS = 30_000L;

    private ActorRuntimeFactory() {
    }

    /**
     * 按配置档位创建 runtime。我让档位决定窗口、邮箱容量与回收策略，一次装配完。
     * <p>
     * 每个档位对应 XML 中一个独立节点，参数互不影响，实现真正的并发/回收隔离；
     * 未显式配置并发窗口时按 {@code availableProcessors × max(档位倍数, 档位下界)} 推导，
     * 其中两个参数都可逐档位覆盖（见 {@link #effectiveWindowFactor} / {@link #effectiveMinWindowFactor}）。
     */
    static ActorRuntime createRuntime(ActorRuntimeProfile profile) {
        ActorRuntimeConfig.RuntimeProfileConfig profileConfig = CONFIG.profileConfig(profile);
        // 我先解析生命周期策略、再定扫描周期，避免"策略允许回收但扫描周期没生效"。
        ActorLifecyclePolicy policy = ActorRuntimeConfig.resolveLifecyclePolicy(profileConfig);
        ActorRecycleTriggerPreset triggerPreset = resolveRecycleTriggerPreset(profileConfig);
        int maxConcurrentTasks = resolveWindow(profileConfig, Runtime.getRuntime().availableProcessors());
        return ActorRuntime.create(profile, new ActorRuntimeSettings(
                maxConcurrentTasks,
                profileConfig.maxMessagesPerSchedule(),
                CONFIG.readyQueueCapacity(),
                profileConfig.mailboxCapacity(),
                policy,
                resolveRecyclerCheckMs(profileConfig),
                ActorRecycleTriggerPolicy.of(
                        triggerPreset,
                        profileConfig.recycleCountTriggerThreshold(),
                        profileConfig.recycleCountTriggerMinGrowth(),
                        profileConfig.recycleCountTriggerCooldownMs(),
                        profileConfig.recyclePressurePermitUsagePercent(),
                        profileConfig.recyclePressureReadyQueueUsagePercent(),
                        profileConfig.recyclePressureTriggerCooldownMs()
                )
        ));
    }

    /**
     * <b>窗口推导的唯一入口</b>。我要求所有需要"这个档位窗口是多少"的地方都走这里，否则两处口径会分叉。
     * <p>
     * 为什么必须唯一：{@code ActorManager.windowOf(ActorRuntimeProfile)} 也要用同一个窗口来收敛模块额度
     * （该方法是 {@code ActorManager} 的私有成员，无法用 {@code @link} 链接，故以文本给出）。
     * 两处各自算一遍，一旦参数口径分叉，就会出现"模块额度比实际窗口还大"这类静默不一致。
     * <p>
     * <b>线程池版的额外一步</b>：算出的窗口还要被共享工作线程池大小封顶
     * （见 {@link #capToWorkerPool(int, int)}）。封顶发生时打 WARN 并同时打印
     * 请求值与池大小 —— 否则"窗口配大了却没提升"在日志里看不出原因。
     *
     * @param profileConfig      档位配置
     * @param availableProcessors 机器可用核数
     * @return 该档位实际生效的窗口大小
     */
    static int resolveWindow(ActorRuntimeConfig.RuntimeProfileConfig profileConfig, int availableProcessors) {
        boolean autoSized = profileConfig.maxConcurrentTasks() <= 0;
        int factor = effectiveWindowFactor(profileConfig);
        int floor = effectiveMinWindowFactor(profileConfig);
        int cores = Math.max(1, availableProcessors);
        int requested = resolveMaxConcurrentTasks(
                profileConfig.maxConcurrentTasks(),
                availableProcessors,
                factor,
                floor
        );
        int workerPoolSize = ActorControlPlane.mailboxPoolSize();
        int window = capToWorkerPool(requested, workerPoolSize);
        // 我打一行说清"这个档位的窗口是怎么来的"，避免倍数/下界被改后出现不可见的偏差。
        ActorLog.defaultLog.info(
                "<ActorRuntimeFactory> window resolved, autoSized={}, windowFactor={}, minWindowFactor={}, "
                        + "factorOverride={}, minFactorOverride={}, availableProcessors={}, "
                        + "requested={}, workerPoolSize={}, resolved={}",
                autoSized,
                factor,
                floor,
                profileConfig.windowFactorOverride(),
                profileConfig.minWindowFactorOverride(),
                cores,
                requested,
                workerPoolSize,
                window
        );
        if (window < requested) {
            ActorLog.defaultLog.warn(
                    "<ActorRuntimeFactory> window capped by shared worker pool, requested={}, "
                            + "workerPoolSize={}, effective={}. Raise Common.sharedWorkerPoolSize to lift "
                            + "this limit (each running mailbox occupies one platform thread).",
                    requested, workerPoolSize, window
            );
        }
        if (autoSized && floor > Math.max(1, factor)) {
            // 典型误配：只把 windowFactor 调小、没调 minWindowFactor，下界会把它抬回去 —— 我为此单独告警。
            ActorLog.defaultLog.warn(
                    "<ActorRuntimeFactory> minWindowFactor overrides windowFactor in auto sizing, "
                            + "windowFactor={}, minWindowFactor={}, resolved={}",
                    factor, floor, window
            );
        }
        return window;
    }

    /**
     * 用共享工作线程池大小给窗口封顶（<b>线程池版独有</b>）。
     * <p>
     * 为什么必须封顶：窗口是"可同时运行的 mailbox 数"上限，而线程池版里一个正在运行的
     * mailbox 占住一个平台线程。窗口大于池大小时，多出来的窗口许可会被
     * <b>池队列里还没开始跑的</b> mailbox 占住 —— 它们既没在跑、又占着名额，
     * 结果是延迟涨、窗口语义失真，而配置与日志都看不出问题。
     * <p>
     * 与虚拟线程版的口径差异：那边 {@code window = cores × max(windowFactor, minWindowFactor)}
     * 可以远大于核数（阻塞让出 carrier），本包把同一条公式的结果再截到池大小。
     * <b>要真正提高并发，必须同时抬高 {@code Common.sharedWorkerPoolSize}</b>。
     * <p>
     * 注意池是<b>全进程共享</b>的：严格来说约束是 {@code Σ(各档位窗口) <= 池大小}。
     * 本方法只保证"单个档位不超过池大小"，另一半靠把池配成不小于各档位窗口之和。
     *
     * @param requested      推导或显式配置出的窗口（未封顶）
     * @param workerPoolSize 共享工作线程池大小
     * @return 封顶后的窗口，至少为 1
     */
    static int capToWorkerPool(int requested, int workerPoolSize) {
        return Math.max(1, Math.min(requested, Math.max(1, workerPoolSize)));
    }

    /**
     * 该档位的生效推导倍数。我按"档位配了用档位的、否则继承 {@code Common.windowFactor}"来取。
     */
    static int effectiveWindowFactor(ActorRuntimeConfig.RuntimeProfileConfig profileConfig) {
        int override = profileConfig.windowFactorOverride();
        return override > 0 ? override : CONFIG.windowFactor();
    }

    /**
     * 该档位的生效推导下界。我按"档位配了用档位的、否则继承代码默认"来取，
     * {@link ActorRuntimeDefaults#MIN_AUTO_WINDOW_FACTOR}。
     */
    static int effectiveMinWindowFactor(ActorRuntimeConfig.RuntimeProfileConfig profileConfig) {
        int override = profileConfig.minWindowFactorOverride();
        return override > 0 ? override : ActorRuntimeDefaults.MIN_AUTO_WINDOW_FACTOR;
    }

    /**
     * 解析 runtime 并发窗口的<b>请求值</b>：默认按核数与 IO 并发倍数推导，显式配置则强制生效。
     * <p>
     * - 配置值 &gt; 0：按显式设定使用（压测 / CPU 密集型 / 特大机型可强制指定），此时倍数与下界都不参与；
     * - 配置值 &lt;= 0 或不填：按 {@code availableProcessors × max(windowFactor, minAutoWindowFactor)} 推导，
     * 避免把核数硬编码进配置、换机器后窗口失配；下界保证 IO 型业务"不手配"也能拿到足够窗口
     * （依据与实际数字见 {@link ActorRuntimeDefaults#MIN_AUTO_WINDOW_FACTOR}）。
     * <p>
     * <b>返回值尚未按工作线程池大小封顶</b>：生产路径请走
     * {@link #resolveWindow(ActorRuntimeConfig.RuntimeProfileConfig, int)}（它再调
     * {@link #capToWorkerPool(int, int)}）；本方法保持纯函数是为了可单测 ——
     * 它不读配置单例、不依赖进程状态，因此可以对着任意核数/倍数组合断言。
     * <p>
     * 为什么需要这个下界：窗口口径是 Little's Law（{@code 窗口 ≈ 目标吞吐 × 单条等待时长}），与核数无关。
     * 按"核数 × 2"推导时 8 核机器只有 16 个窗口 —— 10ms 的 DB 往返下吞吐上限约 1600 msg/s（实测 1335 msg/s），
     * 远低于 IO 型玩法的需求；窗口提到 256 时实测可达 17391 msg/s。被抬高的只是"同时在等 IO 的条数"，
     * 不是"同时占 CPU 的条数"。
     * <p>
     * 注意上段的实测数字来自<b>虚拟线程版</b>（那里"同时在等 IO 的条数"由 carrier 池兜底，
     * 不占平台线程）。本包（线程池版）里这个数字由
     * {@code Common.sharedWorkerPoolSize} 决定，公式结果会被它截断 ——
     * 引用上面的数字前先确认池大小够。
     *
     * @param configuredMaxConcurrentTasks 配置里的窗口值，&lt;= 0 表示自动推导。
     * @param availableProcessors          机器可用核数（JVM 已考虑容器 CPU 配额）。
     * @param windowFactor                 生效的自动推导倍数（档位覆盖或 Common）。
     * @param minAutoWindowFactor          生效的自动推导下界（档位覆盖或代码默认）。
     * @return 请求的窗口大小（未按工作线程池封顶）。
     */
    static int resolveMaxConcurrentTasks(
            int configuredMaxConcurrentTasks,
            int availableProcessors,
            int windowFactor,
            int minAutoWindowFactor
    ) {
        if (configuredMaxConcurrentTasks > 0) {
            return configuredMaxConcurrentTasks;
        }
        int cores = Math.max(1, availableProcessors);
        int factor = Math.max(Math.max(1, windowFactor), Math.max(1, minAutoWindowFactor));
        return cores * factor;
    }

    /**
     * 等价的 3 参重载。我保留下界取代码默认，好让不需要逐档位下界的调用方少写一个参数。
     * <p>
     * 保留它是为了单测与"不需要逐档位下界"的调用方少写一个参数；生产路径请用
     * {@link #resolveWindow(ActorRuntimeConfig.RuntimeProfileConfig, int)}。
     */
    static int resolveMaxConcurrentTasks(
            int configuredMaxConcurrentTasks,
            int availableProcessors,
            int windowFactor
    ) {
        return resolveMaxConcurrentTasks(
                configuredMaxConcurrentTasks,
                availableProcessors,
                windowFactor,
                ActorRuntimeDefaults.MIN_AUTO_WINDOW_FACTOR
        );
    }

    private static long resolveRecyclerCheckMs(ActorRuntimeConfig.RuntimeProfileConfig profileConfig) {
        // 扫描周期我只有一个来源：显式配置 mailboxRecyclerCheckMs；未配（<=0）时用兜底常量。
        // 为什么不按"生命周期策略建议的周期"推导：一个 runtime 只有一个回收线程，
        // 而策略是按 actor 可覆盖的 —— 那个"建议周期"只对 runtime 默认策略成立，
        // 对任何 per-actor 覆写都是死值，属于"配了但永远不生效"（2026-09-23 已删）。
        long configured = profileConfig.mailboxRecyclerCheckMs();
        return configured > 0L ? configured : FALLBACK_MAILBOX_RECYCLER_CHECK_MS;
    }

    private static ActorRecycleTriggerPreset resolveRecycleTriggerPreset(ActorRuntimeConfig.RuntimeProfileConfig profileConfig) {
        return profileConfig.recycleTriggerPreset();
    }
}