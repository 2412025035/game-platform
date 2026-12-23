package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorRuntimeConfig;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 跨 runtime 共享的控制面资源。我把它做成进程级单例、只暴露静态成员。
 * <p>
 * 本包是 {@code com.zyd.game.actor}（虚拟线程版，模块 actor-virtual）的<b>线程池版</b>：
 * 调度结构、策略、回收、观测、有状态 actor 全部与虚拟线程版一致，唯一不同的是
 * <b>mailbox 在哪里执行</b> —— 这里用<b>共享的固定大小平台线程池</b>，
 * 而虚拟线程版用 {@code Executors.newVirtualThreadPerTaskExecutor()}。
 * <p>
 * 为什么不能照搬虚拟线程版的执行器：虚拟线程的价值是"业务消息阻塞（DB/IO）时让出 carrier"，
 * 因此那边可以把并发窗口配到远超核数（例如 12 核配 1032）而不会耗尽平台线程。
 * 线程池没有这个性质 —— 每个正在执行的 mailbox 占住一个平台线程，
 * 窗口超过池大小的部分只会变成<b>池队列里的排队</b>，不是并发。
 * 所以本包额外有一条约束：<b>窗口会被池大小封顶</b>（见
 * {@link ActorRuntimeFactory#resolveMaxConcurrentTasks}），并在被封顶时打 WARN。
 * <p>
 * 为什么共享而不是每个 runtime 各建一套：
 * <ul>
 *   <li><b>工作线程池</b>：真正的并发隔离由各 runtime 自己的
 *       {@link java.util.concurrent.Semaphore}（窗口）完成，本执行器只是任务提交通道；
 *       每个 runtime 各建一个池只会把平台线程总数乘以档位数，而总量恰恰是最稀缺的资源；</li>
 *   <li><b>定时线程池</b>：只承载 watchdog / 周期回收扫描 / 事件触发的立即扫描这类轻量周期任务。
 *       它<b>不承载</b>常驻的 dispatcher —— dispatcher 是每个 runtime 自己的一个平台线程
 *       （见 {@link #newDispatcherThreadFactory()}），避免多个 runtime 争抢固定数量的控制线程造成调度饥饿。</li>
 * </ul>
 * 线程命名规则：工作线程 {@code actor-worker-shared-N}、控制面 {@code actor-control-N}、
 * dispatcher {@code actor-dispatcher-N}（N 从 1 开始），便于线上按线程名定位归属。
 */
public final class ActorControlPlane {
    /**
     * 控制面定时线程池的核心线程数。我把它定成 2：1 会让"立即扫描"排队，3 以上只会增加争抢。
     * <p>
     * <b>不能是 1</b>：三条通道都要用这个池 —— watchdog（每秒一次）、周期回收扫描
     * （{@code mailboxRecyclerCheckMs}）、以及数量/压力通道命中后投递的"0 延迟立即扫描"。
     * 池只有 1 个线程时它们会互相排队：立即扫描要等 watchdog 让出线程，
     * 表现是"事件通道配了却没提前扫"（而这个现象在日志上与"通道没命中"一模一样）。
     * <p>
     * 为什么不是 3 个以上：回收扫描本身用 {@code scanning} 互斥串行化了
     * （快照 + 游标推进必须单线程，见 {@link ActorRuntimeMailboxRecycler}），
     * 再加线程只会增加争抢，不会提高扫描并行度。
     */
    private static final int SCHEDULER_THREADS = 2;

    private static final AtomicInteger WORKER_THREAD_INDEX = new AtomicInteger(1);
    private static final AtomicInteger CONTROL_THREAD_INDEX = new AtomicInteger(1);
    private static final AtomicInteger DISPATCHER_THREAD_INDEX = new AtomicInteger(1);

    /**
     * 全局共享工作线程池：承载 mailbox 执行与 onDestroy 回调。
     * <p>
     * 配置来源 {@code Common.sharedWorkerPoolSize} / {@code Common.sharedWorkerQueueCapacity}
     * （见 {@link ActorRuntimeConfig}）。语义：
     * <ul>
     *   <li><b>池大小 = 全进程真正并行的 mailbox 数上限</b>。它就是本包（线程池版）的
     *       "总量上限"，与虚拟线程版的 carrier 池地位相同；</li>
     *   <li><b>队列有界 + CallerRunsPolicy</b>：池满且队列满时由提交方（即该 runtime 的
     *       dispatcher 线程）直接执行。这是有意的 —— 丢任务比排队更糟，而
     *       "让 dispatcher 执行"必须配合 {@code ActorRuntime#runMailbox} 里的
     *       "dispatcher 线程只跑一个时间片就回调度循环"保护，否则单个热点 actor
     *       会把 dispatcher 占满、饿死 ready 队列里的其它 actor；</li>
     *   <li>线程是 daemon 且<b>永不关闭</b>：它是 JVM 级共享资源，
     *       单个 runtime 的 {@code shutdown()} 只停止自己的 dispatcher 与回收线程。</li>
     * </ul>
     */
    static final ExecutorService MAILBOX_EXECUTOR = createMailboxExecutor();

    /**
     * 控制面定时线程池：watchdog / 周期回收扫描 / 事件触发的立即扫描。
     * <p>
     * 用 AbortPolicy 而非 CallerRunsPolicy：这里是周期任务，堆积比拒绝更危险
     * （CallerRuns 会让调用方线程执行扫描，可能直接拖住提交路径）。
     */
    private static final ScheduledExecutorService CONTROL_SCHEDULER = new ScheduledThreadPoolExecutor(
            SCHEDULER_THREADS,
            controlThreadFactory(),
            new ThreadPoolExecutor.AbortPolicy()
    );

    /**
     * 慢时间片告警的专用线程（见 {@link #watchdogTicker()}）。与 {@link #CONTROL_SCHEDULER} 分开，
     * 是为了让 1 秒的告警节拍不被回收扫描挤占。
     */
    private static final ScheduledExecutorService WATCHDOG_SCHEDULER = new ScheduledThreadPoolExecutor(
            1,
            runnable -> Thread.ofPlatform().daemon(true).name("actor-watchdog").unstarted(runnable),
            new ThreadPoolExecutor.AbortPolicy()
    );

    private ActorControlPlane() {
    }

    /**
     * 共享工作线程池（mailbox 执行 / onDestroy 回调）。
     */
    static ExecutorService mailboxExecutor() {
        return MAILBOX_EXECUTOR;
    }

    /**
     * 共享工作线程池的大小（平台线程数）。
     * <p>
     * 这是本包并发能力的<b>硬上限</b>：窗口配得比它大不会带来更多并发，
     * 只会把 mailbox 堆在池队列里（延迟涨、窗口语义失真）。
     * {@link ActorRuntimeFactory#resolveMaxConcurrentTasks} 用它给窗口封顶。
     */
    static int mailboxPoolSize() {
        return ActorRuntimeConfig.getInstance().sharedWorkerPoolSize();
    }

    /**
     * 共享定时线程池（自愈 / 周期回收扫描 / 立即扫描）。
     * <p>
     * <b>慢时间片告警不在这里</b>：它走 {@link #watchdogTicker()} 的独立线程。理由见那里。
     */
    static ScheduledExecutorService scheduler() {
        return CONTROL_SCHEDULER;
    }

    /**
     * 慢时间片告警的唯一节拍（进程级单例，懒启动）。
     * <p>
     * <b>为什么与回收扫描分开</b>：告警只在 {@code [阈值, 时间片结束)} 这个窗口里能被观察到，
     * 窗口通常只有几秒；曾经它和回收扫描共用本类的定时池，扫描（单次预算
     * {@code RECYCLE_SCAN_TIME_BUDGET_MS}）或大量 runtime 的排队把一次 tick 推迟几秒，
     * 告警就静默丢失，表现为"偶发失败"。独立的一条线程让节拍不再与其它任务竞争。
     * <p>
     * 用 {@code scheduleAtFixedRate} 而不是 {@code fixedDelay}：告警是采样，
     * 宁可偶尔跳过一次采样，也不要因为一次慢 tick 把后续所有 tick 往后推。
     * 回调自身不阻塞（只做无锁读），所以正常情况下不会堆积。
     */
    static WatchdogTicker watchdogTicker() {
        return WatchdogTicker.INSTANCE;
    }

    /**
     * 进程级告警节拍器：一条专用 daemon 线程，每秒把所有登记的 runtime 走一遍。
     * <p>
     * <b>为什么是一个 ticker 而不是每个 runtime 各注册一个周期任务</b>：任务数从
     * N（runtime 数）降到 1，tick 间隔不再随 runtime 数量变化，也不会排在别的任务后面。
     * 每个 runtime 的遍历本身是无锁读（只读 {@code runningSlices} 与邮箱上的两个字段），
     * 所以单线程足够。
     * <p>
     * 登记用弱引用语义：runtime 是短生命周期对象（用例里反复创建），
     * 强引用会让它永远回收不掉。失效条目在每次 tick 时顺带清理。
     */
    static final class WatchdogTicker {
        private static final WatchdogTicker INSTANCE = new WatchdogTicker();

        /** 已登记的 runtime。用并发集合，登记/注销可从任意线程发生。 */
        private final java.util.Set<WatchdogTarget> targets =
                java.util.concurrent.ConcurrentHashMap.newKeySet();

        /** 节拍任务句柄；懒启动、只启动一次。 */
        private final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.ScheduledFuture<?>> ticker =
                new java.util.concurrent.atomic.AtomicReference<>();

        private WatchdogTicker() {
        }

        /**
         * 登记一个 runtime 的告警入口。
         *
         * @param target 告警入口
         * @return 注销句柄（关闭 runtime 时必须调用）
         */
        Runnable register(WatchdogTarget target) {
            targets.add(target);
            ensureRunning();
            return () -> targets.remove(target);
        }

        private void ensureRunning() {
            java.util.concurrent.ScheduledFuture<?> existing = ticker.get();
            if (existing != null && !existing.isDone()) {
                return;
            }
            java.util.concurrent.ScheduledFuture<?> created = WATCHDOG_SCHEDULER.scheduleAtFixedRate(
                    this::tick, ActorRuntimeDefaults.DISPATCHER_WATCHDOG_MS,
                    ActorRuntimeDefaults.DISPATCHER_WATCHDOG_MS, TimeUnit.MILLISECONDS);
            if (!ticker.compareAndSet(existing, created)) {
                created.cancel(false);
            }
        }

        /** 一次节拍：逐个告警，单个 runtime 的异常不影响其它 runtime。 */
        void tick() {
            for (WatchdogTarget target : targets) {
                if (!target.isAlive()) {
                    targets.remove(target);
                    continue;
                }
                try {
                    target.warnSlowSlices();
                } catch (Throwable t) {
                    // 告警自身的异常不能打断别的 runtime 的告警。
                    com.zyd.game.actor.pool.ActorLog.defaultLog.error(
                            "<ActorControlPlane> watchdog tick failure", t);
                }
            }
        }
    }

    /**
     * 告警入口：runtime 关闭后 {@link #isAlive()} 为 false，tick 会顺带摘除它。
     */
    interface WatchdogTarget {
        /** 是否还该被 tick（runtime 未关闭）。 */
        boolean isAlive();

        /** 检查并告警本 runtime 的慢时间片。 */
        void warnSlowSlices();
    }

    /**
     * 为某个 runtime 创建 dispatcher 线程工厂（daemon 平台线程）。我要求名字带全局序号，线上才能按线程名定位归属。
     * <p>
     * dispatcher 必须是<b>独立的平台线程</b>而不是共享池里的一个任务：它要长期阻塞在
     * ready 队列上（{@code poll(timeout)}），放进共享池会占掉一个工作线程。
     */
    static ThreadFactory newDispatcherThreadFactory() {
        return runnable -> Thread.ofPlatform()
                .daemon(true)
                .name("actor-dispatcher-" + DISPATCHER_THREAD_INDEX.getAndIncrement())
                .unstarted(runnable);
    }

    private static ExecutorService createMailboxExecutor() {
        ActorRuntimeConfig config = ActorRuntimeConfig.getInstance();
        int poolSize = config.sharedWorkerPoolSize();
        int queueCapacity = config.sharedWorkerQueueCapacity();
        return new ThreadPoolExecutor(
                poolSize,
                poolSize,
                60L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(queueCapacity),
                workerThreadFactory(),
                new ThreadPoolExecutor.CallerRunsPolicy()
        );
    }

    private static ThreadFactory workerThreadFactory() {
        return runnable -> Thread.ofPlatform()
                .daemon(true)
                .name("actor-worker-shared-" + WORKER_THREAD_INDEX.getAndIncrement())
                .unstarted(runnable);
    }

    private static ThreadFactory controlThreadFactory() {
        return runnable -> Thread.ofPlatform()
                .daemon(true)
                .name("actor-control-" + CONTROL_THREAD_INDEX.getAndIncrement())
                .unstarted(runnable);
    }
}