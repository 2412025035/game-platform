package com.zyd.game.actor.internal;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 跨 runtime 共享的控制面资源。我把它做成进程级单例、只暴露静态成员。
 * <p>
 * 为什么共享而不是每个 runtime 各建一套：
 * <ul>
 *   <li><b>虚拟线程执行器</b>：虚拟线程本来就是 JVM 全局资源（底层共享 carrier 池），
 *       每个 runtime 各建一个 executor 只是多几个对象，并不会带来真正的隔离。
 *       真正的并发隔离由各 runtime 自己的 {@link java.util.concurrent.Semaphore} 完成，
 *       本执行器只是任务提交通道；</li>
 *   <li><b>定时线程池</b>：只承载 watchdog / 回收扫描这类轻量周期任务（当前 2 个线程）。
 *       它<b>不承载</b>常驻的 dispatcher —— dispatcher 是每个 runtime 自己的一个平台线程
 *       （见 {@link #newDispatcherThreadFactory()}），避免多个 runtime 争抢固定数量的控制线程造成调度饥饿。</li>
 * </ul>
 * 线程命名规则：控制面 {@code actor-control-N}，dispatcher {@code actor-dispatcher-N}（N 从 1 开始），
 * 便于线上按线程名定位归属。
 */
public final class ActorControlPlane {
    /**
     * 全局共享虚拟线程执行器。我用它承载 mailbox 执行与 onDestroy 回调：阻塞时让出 carrier，窗口才能远大于核数。
     * <p>
     * 用虚拟线程的原因：业务消息体可能出现阻塞（DB/IO），虚拟线程在阻塞时让出 carrier，
     * 因此"并发窗口"可以远大于物理核数而不会把平台线程耗尽。
     */
    public static final ExecutorService VIRTUAL_THREAD_EXECUTOR =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("actor-vt").factory());
    /**
     * 控制面定时线程池的核心线程数。我把它定成 2：1 会让"立即扫描"排队，3 以上只会增加争抢。
     */
    private static final int SCHEDULER_THREADS = 2;
    private static final AtomicInteger CONTROL_THREAD_INDEX = new AtomicInteger(1);
    private static final AtomicInteger DISPATCHER_THREAD_INDEX = new AtomicInteger(1);
    /**
     * 控制面定时线程池。我让它只承载 watchdog 与回收扫描这类轻量周期任务。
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
     * 共享定时线程池（watchdog / 回收扫描）。我让它被所有 runtime 共用，避免每档位各起一套。
     */
    public static ScheduledExecutorService scheduler() {
        return CONTROL_SCHEDULER;
    }

    /**
     * 为某个 runtime 创建 dispatcher 线程工厂（daemon 平台线程）。我要求名字带全局序号，线上才能按线程名定位归属。
     */
    public static ThreadFactory newDispatcherThreadFactory() {
        return runnable -> Thread.ofPlatform()
                .daemon(true)
                .name("actor-dispatcher-" + DISPATCHER_THREAD_INDEX.getAndIncrement())
                .unstarted(runnable);
    }

    private static ThreadFactory controlThreadFactory() {
        return runnable -> Thread.ofPlatform()
                .daemon(true)
                .name("actor-control-" + CONTROL_THREAD_INDEX.getAndIncrement())
                .unstarted(runnable);
    }
}