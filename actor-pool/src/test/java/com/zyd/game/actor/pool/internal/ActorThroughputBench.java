package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorKey;
import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorMailboxConfig;
import com.zyd.game.actor.pool.ActorRuntimeProfile;
import com.zyd.game.actor.pool.ActorTask;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>提交→执行吞吐基准</b>（不是用例，是诊断工具；有 {@code main}）。
 *
 * <h2>为什么单独一个基准，而不是复用 {@code ActorRecyclePressureBench}</h2>
 * 那个基准的观测目标是"回收触发通道"，场景里塞了空闲 actor、压力阈值、tick 周期 ——
 * 用它量"一次提交/一次时间片的固定开销"会被这些变量淹没。本类只保留两件事：
 * <b>提交线程怎么打</b>与<b>消息体多长</b>，其余（窗口、actor 数、驱动线程数）都是参数。
 *
 * <h2>三个模式回答三个不同的问题</h2>
 * <ul>
 *   <li>{@code --mode=spread}：驱动线程轮转打到 N 个 actor 上 —— 暴露<b>调度侧</b>的成本
 *       （ready 队列、窗口许可、dispatcher 循环、时间片切换）；</li>
 *   <li>{@code --mode=single}：所有驱动线程打<b>同一个</b> actor —— 暴露<b>提交侧</b>的成本
 *       （{@code ActorMailbox.submitLock} 的争用、队列 offer、passivation 标记写入）。
 *       这个模式最容易看出"提交路径上多写一个 volatile / 多一次 CAS"的代价；</li>
 *   <li>{@code --mode=direct}：<b>不经过框架</b>，驱动线程直接把同一段消息体跑完 ——
 *       这是<b>harness 地板</b>（原子计数 + 信号量释放 + 线程调度本身）。
 *       <b>判据</b>：若 spread 已经接近地板，说明框架开销不是瓶颈，不要再优化框架；
 *       若 spread 只有地板的一半，才值得继续找框架里的成本。</li>
 *   <li>{@code --mode=vt}：<b>只留"每个任务一个虚拟线程"这一层</b> —— 把消息体丢给
 *       {@code ActorControlPlane.mailboxExecutor()}（本模块是共享平台线程池），不经任何 actor 代码。
 *       <b>判据</b>：若 {@code vt} 与 {@code spread} 同量级，说明框架自身的记账几乎免费，
 *       成本在执行模型（每时间片一个虚拟线程）；此时继续微优化提交路径没有意义。</li>
 *   <li>{@code --mode=manager}：走<b>真实业务入口</b> —— {@code ActorManager.submit(ActorKey, ...)}，
 *       含模块路由、{@code ActorKey} 编码、模块登记表查找。前三个模式都不经过 {@code ActorManager}，
 *       所以<b>只测 {@code ActorRuntime} 内部</b>；要验证"提交路径上的分配/查找优化"必须用这个模式。</li>
 *   <li>{@code --mode=vtworker} / {@code --mode=ptworker}：<b>回答"常驻 worker 会不会更快"</b> ——
 *       与 {@code vt} 完全同一个负载形状（4 驱动 × 8 在途 = 32 并发），只是把"每任务一个虚拟线程"
 *       换成"32 个<b>常驻</b> worker 从队列取活"：{@code vtworker} 的 worker 是虚拟线程、
 *       {@code ptworker} 的 worker 是平台线程。
 *       <b>判据</b>：这两个数若与 {@code vt} 同档，说明"VT 创建"不是成本，
 *       那么"长驻 worker"这个改造对虚拟线程版<b>没有意义</b> —— 该省的是<b>调度跳数</b>，不是线程创建。</li>
 * </ul>
 *
 * <h2>读法（避免误读）</h2>
 * <ul>
 *   <li><b>看 completed/sec，不看 submitted/sec</b>：提交数会被背压拒绝抬高，而拒绝恰恰说明
 *       "系统没消化"，把它算进吞吐等于自欺；</li>
 *   <li><b>必须 {@code --repeat}≥3 取中位</b>：本机实测单次运行之间可差 10%~25%，
 *       单次差异不能作为"优化有效"的证据；</li>
 *   <li><b>消息体为空（{@code --io=0}）是刻意的</b>：要量的就是框架开销。
 *       真实业务里消息体占大头，框架开销的占比会小得多 —— 所以这里的相对差异
 *       是"上限差异"，不能直接换算成线上收益；</li>
 *   <li><b>与观测开关无关</b>：默认 {@code com.zyd.game.actor.pool.observe=false}，
 *       峰值/拒绝计数不采集；若要用例式地打开，用 JVM 参数
 *       {@code -Dcom.zyd.game.actor.pool.observe=true}（不是程序参数）。</li>
 * </ul>
 *
 * <h2>用法</h2>
 * <pre>
 * java -cp &lt;actor-virtual 的 test classpath&gt; \
 *      com.zyd.game.actor.pool.internal.ActorThroughputBench \
 *      --mode=spread --actors=256 --window=384 --drivers=4 --seconds=5 --repeat=3 [--out=results]
 * </pre>
 * 缺 {@code --out} 时只打印、不落盘（本类在 test 树里，默认不污染 results 目录）。
 *
 * <h2>并发约定</h2>
 * 每个驱动线程各自提交，互不共享可变状态（除计数器）；被测 runtime 是正常的生产实现。
 */
public final class ActorThroughputBench {

    private static final String PREFIX = "bench:task:";
    private static final int DRIVER_QUEUE_DEPTH = 8;
    /**
     * 消息体里做多少次"不可消除"的乘加（{@code --body-spins=}）。
     * <p>
     * <b>为什么不用 {@code System.nanoTime()} 定预算</b>：Windows 上 {@code nanoTime} 的粒度是百纳秒级，
     * 想"烧 500ns"很可能第一次读就超时、一次都没烧到（实测过：请求 500ns 时 direct 仍有 7.6M/s，
     * 说明循环被立刻跳过）。固定迭代次数没有这个问题，且可以先用 {@code direct} 校准"每次迭代多少纳秒"。
     * <p>
     * 用 volatile 写回结果，防止 JIT 把整段循环当死代码消除。
     */
    private static long bodySpins;
    private static volatile long bodySink;
    /** 基准模块是否已登记（{@code manager} 模式只登记一次，理由见 {@link #registerBenchModuleOnce(int)}）。 */
    private static boolean BENCH_MODULE_REGISTERED;
    /** 常驻虚拟线程 worker 池（{@code vtworker} 模式）。 */
    private static ExecutorService VT_WORKER_POOL;
    /** 常驻平台线程 worker 池（{@code ptworker} 模式）。 */
    private static ExecutorService PT_WORKER_POOL;

    private ActorThroughputBench() {
    }

    public static void main(String[] args) throws Exception {
        String mode = stringArg(args, "--mode", "spread");
        int actors = (int) longArg(args, "--actors", 256L);
        int window = (int) longArg(args, "--window", 384L);
        int drivers = (int) longArg(args, "--drivers", 4L);
        int seconds = (int) longArg(args, "--seconds", 5L);
        int repeat = (int) longArg(args, "--repeat", 3L);
        bodySpins = longArg(args, "--body-spins", 0L);
        String out = stringArg(args, "--out", null);

        StringBuilder report = new StringBuilder();
        report.append("ActorThroughputBench mode=").append(mode)
                .append(" actors=").append(actors)
                .append(" window=").append(window)
                .append(" drivers=").append(drivers)
                .append(" seconds=").append(seconds)
                .append(" repeat=").append(repeat)
                .append(" bodySpins=").append(bodySpins)
                .append(" observe=").append(System.getProperty("com.zyd.game.actor.pool.observe"))
                .append('\n');

        List<Double> throughputs = new ArrayList<>();
        for (int rep = 1; rep <= repeat; rep++) {
            Row row = runOnce(mode, actors, window, drivers, seconds);
            throughputs.add(row.completedPerSecond());
            report.append(String.format(Locale.ROOT,
                    "  rep=%d completed=%d rejected=%d elapsed=%.3fs throughput=%.0f/s%n",
                    rep, row.completed(), row.rejected(), row.elapsedSeconds(), row.completedPerSecond()));
        }
        double median = median(throughputs);
        report.append(String.format(Locale.ROOT, "  中位吞吐 = %.0f/s（极差 %.1f%%）%n",
                median, spreadPercent(throughputs)));
        System.out.print(report);
        if (out != null) {
            write(out, report.toString());
        }
    }

    private static Row runOnce(String mode, int actors, int window, int drivers, int seconds) {
        boolean viaManager = "manager".equals(mode);
        if (viaManager) {
            registerBenchModuleOnce(window);
        }
        ActorRuntime runtime = (viaManager || "direct".equals(mode) || "vt".equals(mode))
                ? null
                : ActorRuntime.create(new ActorRuntimeSettings(
                window, 64, 4_096, 4_096, ActorLifecyclePolicy.ALWAYS_ALIVE,
                -1L, ActorRecycleTriggerPolicy.fixedIntervalOnly()));
        AtomicBoolean stop = new AtomicBoolean(false);
        AtomicLong completed = new AtomicLong();
        AtomicLong rejected = new AtomicLong();
        List<Thread> threads = new ArrayList<>();
        try {
            for (int d = 0; d < drivers; d++) {
                int offset = d;
                Thread thread = new Thread(() -> drive(runtime, mode, actors, offset, stop, completed, rejected),
                        "bench-driver-" + d);
                thread.setDaemon(true);
                threads.add(thread);
                thread.start();
            }
            long start = System.nanoTime();
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(seconds * 1_000L);
            stop.set(true);
            for (Thread t : threads) {
                t.join(5_000L);
            }
            long elapsedNanos = System.nanoTime() - start;
            double elapsedSeconds = Math.max(0.001, elapsedNanos / 1_000_000_000.0);
            return new Row(completed.get(), rejected.get(), elapsedSeconds);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("基准被中断", e);
        } finally {
            if (runtime != null) {
                ActorRuntimeTestSupport.shutdownQuietly(runtime);
            }
        }
    }

    /**
     * 一个驱动线程：先攒够 {@link #DRIVER_QUEUE_DEPTH} 条在途再继续提交。
     * <p>
     * <b>为什么要限在途</b>：不限的话驱动线程会把邮箱灌满，测出来的全是"拒绝速率"，
     * 而拒绝路径比正常路径便宜得多 —— 那会得到一个好看但无意义的数。
     * 限在途后每条消息都要真正走完"入队 → 调度 → 执行 → 释放"，量的才是完整路径。
     */
    /**
     * 登记基准用的模块（只登记一次）。
     * <p>
     * <b>为什么必须只登记一次</b>：{@code modulePermit} 是"每模块一个许可池"，
     * 重复登记同一模块会打一条 WARN 并复用旧许可；更要紧的是<b>重复登记会让重复运行之间不可比</b>
     * —— 实测第一版每次重复都重新登记，5 次吞吐从 1.09M 一路掉到 0.71M（极差 54%），
     * 那不是被测代码的差异，而是基准自己的累积效应。
     */
    private static void registerBenchModuleOnce(int window) {
        if (BENCH_MODULE_REGISTERED) {
            return;
        }
        ActorManager.INSTANCE.registerModule("bench", ActorRuntimeProfile.GLOBAL,
                actorId -> ActorMailboxConfig.DEFAULT, ActorThroughputBench.class);
        ActorManager.INSTANCE.modulePermit("bench", window);
        BENCH_MODULE_REGISTERED = true;
    }

    /**
     * 按 {@code --body-spins=} 做固定次数的乘加（0 = 什么都不做）。
     * <p>
     * <b>用途</b>：{@code direct} 与 {@code vt} 的差距若只是"每次投递的固定成本"，
     * 那么给消息体加固定工作量后，两者的<b>绝对差不变、相对差迅速缩小</b>；
     * 反之若差距按比例保持，说明是"整体变慢"。这是区分两种解释的唯一办法。
     */
    private static void burnBodyNanos() {
        int spins = (int) bodySpins;
        if (spins <= 0) {
            return;
        }
        long x = bodySink;
        for (int i = 0; i < spins; i++) {
            x = x * 0x5DEECE66DL + 0xBL;
        }
        bodySink = x;
    }

    /**
     * 常驻 worker 池（只建一次，进程内复用）。
     * <p>
     * <b>池大小 = 并发在途上限</b>（{@code DRIVER_QUEUE_DEPTH × 驱动数 = 32}）：池比这小会让任务在池队列里排队，
     * 量到的就是"池队列"而不是"取活机制"；池比这大则多出的 worker 一直空转，白占内存。
     * <p>
     * 两个变体<b>只有 worker 的线程类型不同</b>（虚拟线程 / 平台线程），
     * 其余（有界队列、拒绝策略、任务体）完全一致 —— 这样比较才只反映线程类型与"创建 vs 常驻"。
     */
    private static ExecutorService workerPool(String mode) {
        if (VT_WORKER_POOL == null) {
            int size = DRIVER_QUEUE_DEPTH * 4;
            VT_WORKER_POOL = new ThreadPoolExecutor(size, size, 0L, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(), Thread.ofVirtual().name("bench-vt-worker-", 0).factory());
            PT_WORKER_POOL = new ThreadPoolExecutor(size, size, 0L, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(), Thread.ofPlatform().name("bench-pt-worker-", 0).daemon(true).factory());
        }
        return "vtworker".equals(mode) ? VT_WORKER_POOL : PT_WORKER_POOL;
    }

    private static void drive(ActorRuntime runtime, String mode, int actors, int offset,
                              AtomicBoolean stop, AtomicLong completed, AtomicLong rejected) {
        Semaphore inFlight = new Semaphore(DRIVER_QUEUE_DEPTH);
        int round = offset;
        while (!stop.get()) {
            try {
                if (!inFlight.tryAcquire(200L, TimeUnit.MILLISECONDS)) {
                    continue;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if ("direct".equals(mode)) {
                // 地板模式：不经过任何框架代码，只走"消息体 + 计数器 + 信号量"，用来给 spread/single 定标。
                burnBodyNanos();
                completed.incrementAndGet();
                inFlight.release();
                continue;
            }
            if ("vt".equals(mode)) {
                // 只保留"每任务一个虚拟线程"：把消息体交给共享虚拟线程执行器，不经 actor 代码。
                try {
                    ActorControlPlane.mailboxExecutor().execute(() -> {
                        burnBodyNanos();
                        completed.incrementAndGet();
                        inFlight.release();
                    });
                } catch (RuntimeException e) {
                    rejected.incrementAndGet();
                    inFlight.release();
                }
                continue;
            }
            if ("vtworker".equals(mode) || "ptworker".equals(mode)) {
                // 与 vt 同一负载形状，但任务交给"常驻 worker"（虚拟线程池 / 平台线程池）。
                try {
                    workerPool(mode).execute(() -> {
                        burnBodyNanos();
                        completed.incrementAndGet();
                        inFlight.release();
                    });
                } catch (RuntimeException e) {
                    rejected.incrementAndGet();
                    inFlight.release();
                }
                continue;
            }
            if ("manager".equals(mode)) {
                // 真实业务入口：ActorKey 编码 + 模块路由 + 模块登记表查找全都在内。
                int slot = Math.floorMod(round, actors);
                round++;
                try {
                    ActorManager.INSTANCE.submit(
                            ActorKey.of("bench", "task", slot),
                            (ActorTask) () -> {
                                burnBodyNanos();
                                completed.incrementAndGet();
                                inFlight.release();
                            });
                } catch (RuntimeException e) {
                    rejected.incrementAndGet();
                    inFlight.release();
                }
                continue;
            }
            String actorId = "single".equals(mode)
                    ? PREFIX + "0"
                    : PREFIX + Math.floorMod(round, actors);
            round++;
            try {
                runtime.submit(actorId, (ActorTask) () -> {
                    burnBodyNanos();
                    completed.incrementAndGet();
                    inFlight.release();
                });
            } catch (RuntimeException e) {
                rejected.incrementAndGet();
                inFlight.release();
            }
        }
    }

    private static double median(List<Double> values) {
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compare);
        return sorted.get(sorted.size() / 2);
    }

    private static double spreadPercent(List<Double> values) {
        double min = values.stream().mapToDouble(Double::doubleValue).min().orElse(0);
        double max = values.stream().mapToDouble(Double::doubleValue).max().orElse(0);
        return min <= 0 ? 0 : (max - min) * 100.0 / min;
    }

    private static void write(String outRoot, String text) throws IOException {
        Path dir = Path.of(outRoot);
        Files.createDirectories(dir);
        Path file = dir.resolve("actor-throughput-bench.txt");
        Files.writeString(file, text, StandardCharsets.UTF_8);
        System.out.println("已写入 " + file.toAbsolutePath());
    }

    private static long longArg(String[] args, String prefix, long defaultValue) {
        String raw = stringArg(args, prefix, null);
        return raw == null ? defaultValue : Long.parseLong(raw);
    }

    private static String stringArg(String[] args, String prefix, String defaultValue) {
        for (String arg : args) {
            if (arg.startsWith(prefix + "=")) {
                return arg.substring(prefix.length() + 1);
            }
        }
        return defaultValue;
    }

    /** 一次运行的读数。 */
    private record Row(long completed, long rejected, double elapsedSeconds) {
        double completedPerSecond() {
            return completed / elapsedSeconds;
        }
    }
}
