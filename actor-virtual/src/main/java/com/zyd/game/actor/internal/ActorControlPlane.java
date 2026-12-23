package com.zyd.game.actor.internal;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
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
     * 共享定时线程池（回收扫描）。我让它被所有 runtime 共用，避免每档位各起一套。
     * <p>
     * <b>慢时间片告警不在这里</b>：它走 {@link #watchdogTicker()} 的独立线程。理由见那里。
     */
    public static ScheduledExecutorService scheduler() {
        return CONTROL_SCHEDULER;
    }

    /**
     * 慢时间片告警的唯一节拍（进程级单例，懒启动）。
     * <p>
     * <b>为什么与回收扫描分开</b>：告警只在 {@code [阈值, 时间片结束)} 这个窗口里能被观察到，
     * 窗口通常只有几秒；曾经它和回收扫描共用这个 2 线程池，扫描（单次预算
     * {@code RECYCLE_SCAN_TIME_BUDGET_MS}）或大量 runtime 的排队把一次 tick 推迟几秒，
     * 告警就静默丢失，表现为"偶发失败"。独立的一条线程让节拍不再与其它任务竞争。
     * <p>
     * 用 {@code scheduleAtFixedRate} 而不是 {@code fixedDelay}：告警是采样，
     * 宁可偶尔跳过一次采样，也不要因为一次慢 tick 把后续所有 tick 往后推。
     * 回调自身不阻塞（只做无锁读），所以正常情况下不会堆积。
     */
    public static WatchdogTicker watchdogTicker() {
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
     * 登记用弱引用：runtime 是短生命周期对象（用例里反复创建），强引用会让它永远回收不掉。
     * 失效条目在每次 tick 时顺带清理。
     */
    public static final class WatchdogTicker {
        private static final WatchdogTicker INSTANCE = new WatchdogTicker();

        /** 已登记的 runtime（弱引用：不阻止回收）。用并发集合，登记/注销可从任意线程发生。 */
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
         * @param target 告警入口（实现里是 {@code observability::warnSlowSlices} 的包装）
         * @return 注销句柄（关闭 runtime 时必须调用）
         */
        public Runnable register(WatchdogTarget target) {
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
                    com.zyd.game.actor.ActorLog.defaultLog.error(
                            "<ActorControlPlane> watchdog tick failure", t);
                }
            }
        }
    }

    /**
     * 告警入口：runtime 关闭后 {@link #isAlive()} 为 false，tick 会顺带摘除它。
     */
    public interface WatchdogTarget {
        /** 是否还该被 tick（runtime 未关闭）。 */
        boolean isAlive();

        /** 检查并告警本 runtime 的慢时间片。 */
        void warnSlowSlices();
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