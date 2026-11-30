package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorRuntimeConfig;
import com.zyd.game.actor.pool.ActorRuntimeStats;

/**
 * actor runtime 的内置默认值常量与纯计算工具。我把它们集中在这里，避免散落成魔数。
 * <p>
 * 集中放置的目的是让 {@link ActorRuntime} / {@link ActorMailbox} 只保留"状态与流程"，
 * 避免常量与实例字段混排；这些值都<b>不可通过配置覆盖</b>，属于框架稳定性参数（改它们要重新验证用例）。
 * <p>
 * 可配置项（并发窗口、时间片、邮箱容量、回收策略…）不在这里，见 {@link ActorRuntimeConfig}
 * 与 {@link ActorRuntimeSettings}。
 */
public final class ActorRuntimeDefaults {
    /**
     * dispatcher 看门狗检查周期（毫秒）。我按它决定"dispatcher 挂了最多多久被拉起"。
     */
    public static final long DISPATCHER_WATCHDOG_MS = 1000L;
    /**
     * dispatcher 空转时的最大等待时间（毫秒）。我让它够长以省 CPU、够短以不漏新任务。
     */
    public static final long READY_QUEUE_POLL_TIMEOUT_MS = 200L;
    /**
     * 自动推导并发窗口时的"每核倍数下界"。我加下界是因为纯按核数推导会把 IO 型玩法限制住。
     * <p>
     * 为什么需要下界：窗口的正确口径是 Little's Law —— {@code 窗口 ≈ 目标吞吐 × 单条消息等待时长}，
     * 与核数无关；而业务消息以 DB/Redis/RPC 等待为主（非 CPU 密集），10ms 的往返下
     * "核数 × 2" 会把 8 核机器的吞吐上限压到 1000 出头 msg/s。实测（12 核、2000 条消息、每条模拟 10ms IO）：
     * 窗口 16 → 1335 msg/s；64 → 4474；256 → 17391；1024 → 17699（已饱和）。
     * <p>
     * 因此自动推导的每核倍数不低于本值（8 核机器 = 256 个窗口，对应 10ms IO 下约 2.5 万 msg/s 的能力）。
     * 配置里把 {@code Common.windowFactor} 配得更大时按配置走；要"更小的窗口"（CPU 密集型）
     * 请在档位节点显式写 {@code maxConcurrentTasks} —— 那条路径完全按原值生效，不受本常量影响。
     * <p>
     * 仍然有界，三个必须同时满足的前提：
     * <ul>
     *   <li><b>真正并行度由工作线程池大小决定</b>（虚拟线程版是 carrier 池
     *       {@code jdk.virtualThreadScheduler.parallelism}，默认 = 核数；本包是
     *       {@code Common.sharedWorkerPoolSize}）。窗口大于它只会让消息在池队列里排队
     *       （尾延迟上升），不会提升吞吐 —— 因此本包会用池大小给窗口封顶
     *       （见 {@link ActorRuntimeFactory#capToWorkerPool(int, int)}）；</li>
     *   <li>下游连接池必须能承接同样多的在途请求，否则排队位置只是从 actor 挪到连接池，
     *       还失去了 {@link ActorRuntimeStats#rejectedSubmissions()} 这个背压信号；</li>
     *   <li>窗口是"邮箱满"之后最后一道背压闸门，不建议为了数字好看继续放大。</li>
     * </ul>
     * <p>
     * <b>本包的额外约束</b>：上面的倍数公式只是"请求值"，实际窗口还要被
     * {@code Common.sharedWorkerPoolSize} 截断。想让本常量真正生效，
     * 池大小必须 ≥ {@code 核数 × 32}（12 核 = 384）。
     */
    public static final int MIN_AUTO_WINDOW_FACTOR = 32;
    /**
     * 回收扫描周期下限（毫秒）。我加它是为了防止把周期配得过密、白占控制面线程。
     */
    static final long MIN_MAILBOX_RECYCLER_CHECK_MS = 1000L;
    /**
     * 优雅关闭单次等待的最小时间（毫秒）。我给它一个下限，避免配成 0 时关闭根本不等人。
     */
    public static final long MIN_GRACEFUL_SHUTDOWN_WAIT_MS = 1000L;
    /**
     * 回收扫描每批的条目数下限。我加它避免批量算得过小、扫描效率掉下来。
     * <p>
     * 实际批量由 {@link ActorRuntimeMailboxRecycler#resolveScanBatch(int, long, int)} 自适应放大：<b>批量与扫描周期、
     * actor 数量三方联动</b>，使"全量一轮"不超过 {@link #RECYCLE_SCAN_TARGET_FULL_PASS_MS}。
     */
    static final int RECYCLE_SCAN_BATCH_SIZE = 1024;
    /**
     * 回收扫描"全量一轮"的目标时长（毫秒）。我把它作为自适应批量的换算基准。
     * <p>
     * 为什么需要它：批量固定时，"全量一轮"的时间 = ceil(N / 批量) × 扫描周期，与 actor 数量成正比 ——
     * 2 万常驻 actor、30s 周期、批量 1024 时一轮要 10 分钟，于是"空闲 5 分钟回收"实际会变成 15 分钟。
     * 有了目标时长，批量会随 N 自动放大，回收的有效延迟就有上界。
     */
    static final long RECYCLE_SCAN_TARGET_FULL_PASS_MS = 300_000L;
    /**
     * 单次扫描的时间预算（毫秒）。我按预算让出线程，而不是"必须扫完这一批"。
     * <p>
     * 控制面只有 2 个线程服务所有 runtime，一次扫描占太久会拖慢所有档位的回收与看门狗；
     * 因此每轮扫到时间预算就停下，光标留在原处，下个周期继续（分段扫描本来就是可中断的）。
     */
    static final long RECYCLE_SCAN_TIME_BUDGET_MS = 200L;
    /**
     * 一次 mailbox 执行持续多久后告警（毫秒）。我用它抓"消息体卡住"，阈值取得偏保守以免误报。
     * <p>
     * 消息体是业务代码，一条 {@code while(true)}/无超时的阻塞调用就会<b>永久占住一个并发窗口许可</b>
     * （窗口默认是"核数 × 32"起，卡住的 actor 足够多时同样会把整个 runtime 打死，而且没有任何日志）。
     * 这里只做"看得见"：超过阈值就按 actorId 打 WARN，不中断执行（中断执行线程会打断业务写操作，
     * 比"卡住"更难排查）。
     * 判定在 dispatcher 看门狗的每秒节拍上做，因此实际告警延迟 ≈ 阈值 + 最多 1 秒。
     */
    static final long SLOW_SLICE_WARN_MS = 5_000L;
    /**
     * 同一 actor 的慢消息告警最小间隔（毫秒）。我加它避免慢消息把日志刷爆。
     */
    static final long SLOW_SLICE_WARN_INTERVAL_MS = 60_000L;
    /**
     * 同一 actor 的"邮箱满"告警最小间隔（毫秒）。我加它避免背压把日志刷爆。
     * <p>
     * 触发条件：邮箱满时每次拒绝都会走到告警点（{@code ActorMailbox#offer}），而背压一旦发生
     * 往往是<b>持续</b>的（下游慢 → 队列一直满）—— 生产实测里这种形态能到每秒上千次拒绝，
     * 每次都打一条 WARN 的结果是：日志被刷满、真正有用的行被挤出缓冲区，
     * 而且日志写入本身就在<b>提交热路径</b>上（会进一步拖慢已经在背压的系统）。
     * <p>
     * 做法：首次必打，之后每本间隔至多一次，并把"期间被抑制的次数"一起打出来 ——
     * 精确的拒绝总数另有计数器（{@code ActorRuntimeObservability#rejectedSubmissions}），
     * 所以限流只影响"日志行数"，不影响可观测性。
     */
    static final long MAILBOX_FULL_WARN_INTERVAL_MS = 10_000L;

    /**
     * 判定这次"邮箱满"拒绝是否需要打 WARN。首次（{@code lastWarnedAtMillis == 0}）必打，
     * 之后每 {@link #MAILBOX_FULL_WARN_INTERVAL_MS} 至多一次。
     * <p>
     * 时钟回拨（{@code now < last}）时我<b>选择再打一次</b>而不是静默：否则要等到时钟追上上次
     * 记录点才会恢复告警，那段时间的背压将完全不可见（而背压正是最需要看的）。
     *
     * @param lastWarnedAtMillis 上次告警时间；{@code 0} 表示从未告警
     * @param nowMillis          当前时间
     * @return true 表示本次应当输出 WARN
     */
    static boolean shouldWarnMailboxFull(long lastWarnedAtMillis, long nowMillis) {
        return lastWarnedAtMillis == 0L
                || nowMillis < lastWarnedAtMillis
                || nowMillis - lastWarnedAtMillis >= MAILBOX_FULL_WARN_INTERVAL_MS;
    }
    /**
     * 单次提交遇到"邮箱刚被回收"时的最大重试次数。我给它上限，避免一直重试打转。
     * <p>
     * 重试是必要的（提交与回收天然有竞态窗口），但必须有上界：连续多次都拿到已退休邮箱，
     * 说明回收扫描过密或该 actorId 的活跃度判定异常，此时快速失败比无限自旋更安全（便于暴露问题）。
     */
    public static final int MAILBOX_ACQUIRE_MAX_ATTEMPTS = 3;
    /**
     * dispatcher 提交 mailbox 时允许连续失败多少次。我按它决定"继续重试还是让消息快速失败"。
     * <p>
     * 失败意味着"执行器暂时不可用"。容忍几次是为了扛住偶发拒绝（例如线程创建瞬时受挫）；
     * 但持续失败时继续"出队 → 重入队"会变成高频自旋（ready 队列非空时 {@code pollFirst} 不会阻塞），
     * 既救不回消息也掩盖故障 —— 因此<b>达到</b>本阈值就把该邮箱的待处理消息快速失败并告警，
     * 让调用方拿到明确异常，而不是静默悬挂。
     */
    public static final int SCHEDULE_FAILURE_TOLERANCE = 8;
    /**
     * runtime 关闭的异常消息文本。我把它做成常量：用例与日志都按它断言。
     */
    public static final String RUNTIME_CLOSED_MESSAGE = "actor runtime is closed";
    /**
     * 关闭时丢弃可舍弃消息的异常文本。我要求统一措辞，好让调用方一眼认出"这是关服丢的"。
     */
    public static final String RUNTIME_DROPPED_EXCEPTION_MESSAGE = "actor message discarded on runtime shutdown";
    /**
     * 未显式指定生命周期策略时的全局兜底策略。我取"永久保活"：不回收比按猜的时长回收安全。
     */
    public static final ActorLifecyclePolicy LIFECYCLE_POLICY = ActorLifecyclePolicy.ALWAYS_ALIVE;
    /**
     * 等待模块许可失败后的重试退让（毫秒）。我用 1ms：够让出 CPU，又不至于把延迟拉长。
     * <p>
     * 为什么需要：拿不到模块许可时邮箱会重新入队，若队列里只有它一个，dispatcher 会
     * "出队 → tryAcquire 失败 → 入队"地空转（CPU 打满且无进展）。退让 1ms 把空转压到最多 1000 次/秒，
     * 而模块许可通常在消息执行结束后立刻释放，因此 1ms 的额外延迟可以忽略。
     */
    public static final long MODULE_PERMIT_RETRY_PARK_MS = 1L;
    /**
     * 优雅关闭的默认等待时长（毫秒）。我按"够排空常见收尾"来定，超时就强制收敛。
     */
    public static final long GRACEFUL_SHUTDOWN_TIMEOUT_MS = 15_000L;
    /**
     * 优雅关闭期间的轮询间隔（毫秒）。我用它控制"多久检查一次是否排空"。
     */
    public static final long GRACEFUL_SHUTDOWN_POLL_MS = 20L;
    /**
     * passivation 连续失败多少次打一次告警。我加它避免落库故障时把日志刷爆。
     */
    public static final int PASSIVATION_FAILURE_WARN_EVERY = 5;
    /**
     * passivation 重试退避基准（毫秒）。我按指数退避：立刻重试会把失败的落库打成风暴。
     */
    private static final long PASSIVATION_RETRY_BASE_MS = 5_000L;
    /**
     * passivation 重试退避上限（毫秒）。我加上限，避免退避到"再也不重试"。
     */
    private static final long PASSIVATION_RETRY_MAX_MS = 120_000L;

    private ActorRuntimeDefaults() {
    }

    /**
     * passivation 重试退避：5s 起按 2 倍指数增长、上限 2 分钟。我把口径写在这里，避免两处各算一套。
     * <p>
     * 退避是必要的：passivation 通常是落库/写外部存储，失败往往因为依赖不可用，
     * 立即重试只会把回收线程和依赖一起打爆。
     *
     * @param failures 连续失败次数（从 1 开始）
     */
    public static long passivationBackoffMillis(int failures) {
        int shift = Math.min(Math.max(0, failures - 1), 5);
        return Math.min(PASSIVATION_RETRY_BASE_MS << shift, PASSIVATION_RETRY_MAX_MS);
    }
}