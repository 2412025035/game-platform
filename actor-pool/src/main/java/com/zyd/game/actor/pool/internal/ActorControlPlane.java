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
     * 共享定时线程池（watchdog / 周期回收扫描 / 立即扫描）。
     */
    static ScheduledExecutorService scheduler() {
        return CONTROL_SCHEDULER;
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