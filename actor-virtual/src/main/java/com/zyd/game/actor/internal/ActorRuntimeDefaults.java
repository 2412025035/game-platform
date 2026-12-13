package com.zyd.game.actor.internal;

import com.zyd.game.actor.ActorLifecyclePolicy;
import com.zyd.game.actor.ActorRuntimeConfig;
import com.zyd.game.actor.ActorRuntimeStats;

/**
 * actor runtime 的内置默认值常量与纯计算工具。我把它们集中在这里，避免散落成魔数。
 * <p>
 * 集中放置的目的是让 {@link ActorRuntime} / {@link ActorMailbox} 只保留"状态与流程"，
 * 避免常量与实例字段混排；这些值都<b>不可通过配置覆盖</b>，属于框架稳定性参数（改它们要重新验证用例）。
 * <p>
 * XML 可配置项（窗口来源、时间片、邮箱容量、生命周期）见 {@link ActorRuntimeConfig}；
 * 回收扫描周期与触发阈值的内建默认值也集中在本类，测试可直接构造 {@link ActorRuntimeSettings} 覆盖。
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
     * 默认回收扫描周期（毫秒）。配置面不再暴露这个内部节拍；测试可直接构造
     * {@link ActorRuntimeSettings} 使用更短周期。
     */
    public static final long DEFAULT_MAILBOX_RECYCLER_CHECK_MS = 30_000L;
    /** 默认数量触发阈值：可回收邮箱达到该数量后才考虑数量通道。 */
    static final int DEFAULT_RECYCLE_COUNT_THRESHOLD = 10_000;
    /** 默认数量触发最小增长量，避免少量新建就反复触发全量扫描。 */
    static final int DEFAULT_RECYCLE_COUNT_MIN_GROWTH = 500;
    /** 默认数量触发兜底冷却时间（毫秒）。 */
    static final long DEFAULT_RECYCLE_COUNT_COOLDOWN_MS = 180_000L;
    /** 默认压力触发的窗口使用率阈值（百分比）。 */
    static final int DEFAULT_RECYCLE_PRESSURE_PERMIT_PERCENT = 90;
    /** 默认压力触发的 ready 队列使用率阈值（百分比）。 */
    static final int DEFAULT_RECYCLE_PRESSURE_READY_QUEUE_PERCENT = 80;
    /** 默认压力触发冷却时间（毫秒）。 */
    static final long DEFAULT_RECYCLE_PRESSURE_COOLDOWN_MS = 10_000L;
    /**
     * 回收扫描周期下限（毫秒）。仅内部测试与显式构造 settings 时约束密度。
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
     * 这里只做"看得见"：超过阈值就按 actorId 打 WARN，不中断执行（中断虚拟线程的语义风险更大）。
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
