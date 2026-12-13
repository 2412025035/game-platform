package com.zyd.game.windowbench;

import com.zyd.game.actor.ActorRuntimeMonitor;
import com.zyd.game.actor.ActorLane;
import com.zyd.game.actor.ActorRuntimeStats;
import com.zyd.game.actor.TypePermitStats;
import com.zyd.game.windowbench.load.AdapterLoader;
import com.zyd.game.windowbench.load.LoadSource;
import com.zyd.game.windowbench.load.SyntheticLoad;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 子进程入口：在<b>一个固定窗口</b>下灌一遍负载，把结果以一行协议文本打印到 stdout。
 * <p>
 * 为什么要子进程：{@link com.zyd.game.actor.ActorRuntimeConfig} 是进程级单例，
 * 且 {@code ActorRuntime} 是包内可见实现（外部无法注入窗口）。所以"换窗口"只能换进程 ——
 * 代价是每个窗口一次 JVM 启动，换来的是每个窗口都走<b>与生产完全相同</b>的路径：
 * 读 {@code actor/actor_runtime.xml} → 推导窗口 → 建 runtime。
 * 父进程为每个窗口生成一份 XML 放在临时目录并置于 classpath 最前（见 {@link com.zyd.game.windowbench.cli.SingleRunMain}）。
 * <p>
 * 计时口径（决定结论是否正确）：
 * <ul>
 *   <li>模拟负载能<b>分开</b>测到"服务时长"与"排队等待"（由 {@link LoadSource} 自己记录）；
 *       只记提交与完成两点会把排队算进服务时长，进而按 Little's Law 换算出的窗口被系统性放大；</li>
 *   <li>真实业务负载只有端到端，报告里明确标注 {@code serviceTiming=false}，避免被误用。</li>
 * </ul>
 *
 * <h2>为什么这里还留着 System.out / System.err</h2>
 * 本类的 stdout 是<b>协议通道</b>（父进程 {@link BenchExecutor} 按前缀解析结果行），stderr 是
 * 失败现场。它们不是"打印给人看的日志"，所以既不走 {@link Report}（会随留底被改写去向），
 * 也不走 {@link BenchLog}（会加上时间/级别前缀，父进程就解析不到了）。
 * 真正的诊断日志用 {@link BenchLog#of}，它会经父进程透传进 {@code report.txt}。
 */
public final class BenchRunner {

    /**
     * 采样间隔（毫秒）。
     * <p>
     * 取 2ms：真实业务负载常常很快（内存型操作可达数万 msg/s），采样间隔直接决定能不能
     * 抓到并发峰值。读一次 {@code runningSlices} 只是两次 {@code size()} 调用，
     * 2ms 的代价可以忽略；更粗的间隔会让"并发深度"这一列基本失去意义。
     */
    private static final long CPU_SAMPLE_INTERVAL_MS = 2L;

    private BenchRunner() {
    }

    static void main(String[] args) {
        // 与其它入口一致：统一编码、装日志。子进程的输出会经父进程透传进 report.txt（见 BenchExecutor），
        // 所以这里记的日志同样是留底的一部分。
        ConsoleEncoding.apply();
        BenchLog.init();
        BenchPlan plan = parsePlan(args);
        try {
            // 这一行是"协议通道"，不是日志：父进程按 BenchResult.RESULT_PREFIX 解析它。
            // 因此它必须原样写到真正的 stdout —— 不能走 Report（会被 runRecorder 的 tee 改写去向）
            // 也不能走日志（会加上时间/级别前缀，父进程就解析不到了）。
            System.out.println(run(plan).encode());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail(e);
        } catch (RuntimeException e) {
            fail(e);
        }
    }

    /**
     * 失败时的协议输出：{@code BENCH_FAILED} 一行 + 原始堆栈。
     * <p>
     * 同样走真正的 stderr（不是日志）：父进程把子进程 stderr 并进 stdout 一起读，
     * 这一行是"子进程死了但没回传结果"时唯一的现场。加时间戳前缀反而会让它不好辨认。
     */
    private static void fail(Exception e) {
        System.err.println("BENCH_FAILED " + e.getClass().getSimpleName() + ": " + e.getMessage());
        e.printStackTrace(System.err);
        System.exit(1);
    }

    /**
     * 执行一次基准并汇总指标。
     */
    public static BenchResult run(BenchPlan plan) throws InterruptedException {
        // 驱动模块只服务模拟负载；真实业务适配器走自己的业务模块。
        // 构造它没有副作用（模块名不冲突），但能让模拟负载在 prepare 前就可用。
        BenchDriverEntry.of(plan);
        LoadSource load = plan.usesAdapter()
                ? AdapterLoader.load(plan.adapterClass(), plan.adapterSource(), BenchRunner.class.getClassLoader())
                : new SyntheticLoad();
        try {
            load.prepare(plan);
        } catch (Exception e) {
            throw new IllegalStateException("负载准备失败（prepare）：" + e.getMessage(), e);
        }

        int total = plan.messages();
        long[] submittedNanos = new long[total];
        long[] doneNanos = new long[total];
        CountDownLatch done = new CountDownLatch(total);
        AtomicInteger accepted = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();

        verifyRequestedTypeCap(plan);
        Sampler sampler = Sampler.start(plan.profile());
        long wallStart = System.nanoTime();
        for (int i = 0; i < total; i++) {
            final int index = i;
            long actorId = plan.actorIdOf(index);
            long submittedAt = System.nanoTime();
            try {
                CompletableFuture<?> future = load.submit(index, actorId);
                if (future == null) {
                    // 未被受理（背压）：不计延迟，只记 rejected。
                    rejected.incrementAndGet();
                    done.countDown();
                    continue;
                }
                submittedNanos[index] = submittedAt;
                accepted.incrementAndGet();
                future.whenComplete((value, error) -> {
                    doneNanos[index] = System.nanoTime();
                    done.countDown();
                });
            } catch (RejectedExecutionException e) {
                // 邮箱满 = 设计好的背压，不是错误。
                rejected.incrementAndGet();
                done.countDown();
            }
        }
        boolean finished = done.await(plan.timeoutMs(), TimeUnit.MILLISECONDS);
        double wallMs = (System.nanoTime() - wallStart) / 1_000_000.0d;
        Sampler.Sample sample = sampler.stop();
        return aggregate(plan, load, submittedNanos, doneNanos,
                accepted.get(), rejected.get(), !finished, wallMs, sample);
    }

    /**
     * 配置 cap 与入口代码 cap 同时存在时，代码值优先。压测若仍按请求的 XML 值解读曲线，
     * 会得到“扫描了某个额度”的假结论，因此在发压前直接失败并说明修法。
     */
    private static void verifyRequestedTypeCap(BenchPlan plan) {
        String actorType = plan.effectiveTargetModule();
        TypePermitStats stats = ActorRuntimeMonitor.modulePermitSnapshot(actorType);
        if (plan.modulePermit() <= 0) {
            if (stats != null) {
                throw new IllegalStateException(
                        "本次请求 modulePermit=0（不声明 XML cap），但目标类型 " + actorType
                                + " 仍有实际 cap=" + stats.maxConcurrentTasks()
                                + "（source=" + stats.permitSource() + "），无法作为共享 lane 的无界基线。"
                                + "请移除入口构造器中的固定 cap，或改用该固定值进行有界扫描。");
            }
            return;
        }
        if (stats == null) {
            throw new IllegalStateException(
                    "目标类型 " + actorType + " 没有已生效的 Type cap，无法扫描 modulePermit="
                            + plan.modulePermit() + "。请确认适配器已在 prepare 阶段登记该入口，"
                            + "且 --targetModule 填的是 actorType。");
        }
        int requested = Math.min(plan.modulePermit(), plan.window());
        if (stats.maxConcurrentTasks() != requested) {
            throw new IllegalStateException(
                    "目标类型 " + actorType + " 的实际 cap=" + stats.maxConcurrentTasks()
                            + "，与本次请求的 " + requested + " 不一致（source=" + stats.permitSource()
                            + "）。代码构造器显式 cap 优先于临时 XML；请移除该代码 cap，"
                            + "或直接扫描代码中固定的 cap 值。");
        }
    }

    /**
     * 把原始时间戳整理成分位数与吞吐。
     */
    private static BenchResult aggregate(
            BenchPlan plan,
            LoadSource load,
            long[] submittedNanos,
            long[] doneNanos,
            int accepted,
            int rejected,
            boolean incomplete,
            double wallMs,
            Sampler.Sample sample
    ) {
        boolean serviceTiming = load.ownsBody();
        List<Long> serviceUs = new ArrayList<>(accepted);
        List<Long> queueMs = new ArrayList<>(accepted);
        List<Long> e2eMs = new ArrayList<>(accepted);
        for (int i = 0; i < submittedNanos.length; i++) {
            if (submittedNanos[i] == 0L || doneNanos[i] == 0L) {
                continue;
            }
            e2eMs.add((doneNanos[i] - submittedNanos[i]) / 1_000_000L);
            if (serviceTiming) {
                long service = load.serviceNanos(i);
                long queue = load.queueNanos(i);
                if (service > 0L) {
                    serviceUs.add(service / 1_000L);
                    queueMs.add(queue / 1_000_000L);
                }
            }
        }
        double throughput = wallMs <= 0.0d ? 0.0d : e2eMs.size() * 1_000.0d / wallMs;
        ActorRuntimeStats stats = ActorRuntimeMonitor.snapshot(plan.profile());
        return new BenchResult(
                plan.window(),
                plan.actors(),
                plan.messages(),
                accepted,
                e2eMs.size(),
                rejected,
                incomplete,
                wallMs,
                throughput,
                percentile(serviceUs, 50),
                percentile(serviceUs, 99),
                percentile(queueMs, 50),
                percentile(queueMs, 99),
                percentile(e2eMs, 50),
                percentile(e2eMs, 99),
                e2eMs.isEmpty() ? 0L : maxOf(e2eMs),
                sample.peakRunning,
                sample.maxCpuPercent,
                stats == null ? -1 : stats.mailboxCount(),
                serviceTiming,
                statsSummary(plan, stats)
        );
    }

    /**
     * 结果行里的 {@code stats} 字段：档位快照 + <b>被测模块的额度快照</b>。
     * <p>
     * 为什么要把模块额度也带出来：报告要能回答"这一轮到底给了它多少额度"，而配置里写的值
     * 会被窗口约束（同一窗口下 {@code Σ(permit) ≤ 窗口}，超了注册即失败），也可能被模块代码里的
     * 显式数字覆盖 —— 只写着"我配了 64"是不够的，实际生效值才是解释吞吐的那个数。
     * 这里带上的是<b>收尾时刻</b>的额度快照（{@code inFlight} 因此是收尾瞬时值，
     * 但 {@code permit} 是全程不变的实际生效值）。
     */
    private static String statsSummary(BenchPlan plan, ActorRuntimeStats stats) {
        StringBuilder sb = new StringBuilder(stats == null ? "n/a" : stats.summary());
        TypePermitStats moduleStats = ActorRuntimeMonitor.modulePermitSnapshot(plan.effectiveTargetModule());
        if (moduleStats != null) {
            // 标记用 BenchResult 里的常量（那里是唯一一份定义）：摘取端靠它定位，
            // 两边各写一份字面量必然漂移，而漂移的表现是"额度那一行凭空消失"。
            sb.append(" ").append(BenchResult.TARGET_MODULE_MARKER).append(moduleStats.summary());
        }
        return sb.toString();
    }

    /**
     * 最近秩法分位数：样本量足够时与插值法差异可忽略，且不引入额外假设。
     */
    private static long percentile(List<Long> values, int percent) {
        if (values.isEmpty()) {
            return 0L;
        }
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compareTo);
        int index = (int) Math.ceil(percent / 100.0d * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
    }

    private static long maxOf(List<Long> values) {
        long max = Long.MIN_VALUE;
        for (long value : values) {
            max = Math.max(max, value);
        }
        return max == Long.MIN_VALUE ? 0L : max;
    }

    /**
     * 解析子进程参数。父进程通过 {@link BenchPlan#toChildArgs} 生成，两边字段一一对应。
     */
    static BenchPlan parsePlan(String[] args) {
        Map<String, String> options = new HashMap<>();
        for (String arg : args) {
            if (!arg.startsWith("--")) {
                continue;
            }
            int eq = arg.indexOf('=');
            if (eq > 0) {
                options.put(arg.substring(2, eq), arg.substring(eq + 1));
            }
        }
        String adapterClass = options.get("adapterClass");
        String adapterSource = options.get("adapterSource");
        int window = intOf(options, "window", 256);
        int messages = intOf(options, "messages", 20_000);
        long io = longOf(options, "io", 10L);
        long cpu = longOf(options, "cpu", 0L);
        return new BenchPlan(
                window,
                Options.profileOf(options.getOrDefault("profile", "NORMAL")),
                messages,
                intOf(options, "actors", 500),
                io,
                cpu,
                intOf(options, "cpuPercent", 0),
                intOf(options, "modulePermit", 0),
                options.getOrDefault("targetModule", BenchPlan.DRIVER_MODULE),
                intOf(options, "mailbox", 2048),
                intOf(options, "readyQueue", 65_536),
                longOf(options, "timeout", BenchPlan.defaultTimeoutMs(window, messages, io, cpu, adapterClass != null)),
                adapterClass,
                adapterSource
        );
    }

    private static int intOf(Map<String, String> options, String key, int defaultValue) {
        String value = options.get(key);
        return value == null ? defaultValue : Integer.parseInt(value.trim());
    }

    private static long longOf(Map<String, String> options, String key, long defaultValue) {
        String value = options.get(key);
        return value == null ? defaultValue : Long.parseLong(value.trim());
    }

    /**
     * 采样器：同时采<b>进程 CPU</b>与<b>并发执行数</b>，按 {@link #CPU_SAMPLE_INTERVAL_MS} 的间隔循环。
     * <p>
     * 为什么并发执行数要取自框架而不是自己数"已提交未完成"：
     * 后者是<b>队列里的消息数</b>（可达 actor 数 × 邮箱容量，几万），与"窗口利用率"完全不是一回事。
     * {@code ActorRuntimeMonitor} 暴露的 {@code runningSlices} 才是"同时有几个邮箱在执行"，
     * 它的上限就是窗口 —— 这正是判断"窗口有没有被压满"需要的量。
     * <p>
     * 采样是<b>下界</b>（可能错过瞬时峰值），所以诊断里只在<b>结构上</b>能确定压不满时
     * （actor 数 &lt; 窗口）才下"被 actor 数限制"的结论。
     * <p>
     * 注意下界的适用范围：消息体只有几微秒时（内存型操作），即使采样间隔已经压到
     * {@link #CPU_SAMPLE_INTERVAL_MS} 毫秒级，抽点也基本读不到非零的 {@code runningSlices} ——
     * 实测出现过"窗口 512、peakRunning 0"。要测窗口容量本身，请用带 IO 等待的负载
     * （{@code --io=10}）让消息真正阻塞，那时 {@code peakRunning} 会等于窗口。
     */
    private static final class Sampler {
        private final com.zyd.game.actor.ActorLane profile;
        private final java.lang.management.OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
        private volatile boolean running = true;
        private volatile double maxCpuPercent = -1.0d;
        private volatile int peakRunning;
        private Thread thread;

        private Sampler(com.zyd.game.actor.ActorLane profile) {
            this.profile = profile;
        }

        private static Sampler start(com.zyd.game.actor.ActorLane profile) {
            Sampler sampler = new Sampler(profile);
            // 先读一次做预热：getProcessCpuLoad 首次调用没有基线，必然返回 -1；
            // 不预热的话，跑得短的场景一个有效样本都拿不到。
            sampler.processCpuLoad();
            // 负载开始前先建好 runtime 并读一次，避免第一条样本落在"还没建 runtime"的时候。
            sampler.sampleRunning();
            sampler.thread = Thread.ofPlatform()
                    .daemon(true)
                    .name("windowbench-sampler")
                    .start(sampler::loop);
            return sampler;
        }

        private void loop() {
            while (running) {
                sampleOnce();
                try {
                    TimeUnit.MILLISECONDS.sleep(CPU_SAMPLE_INTERVAL_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        private void sampleOnce() {
            double load = processCpuLoad();
            if (load >= 0.0d) {
                maxCpuPercent = Math.max(maxCpuPercent, load * 100.0d);
            }
            sampleRunning();
        }

        private void sampleRunning() {
            ActorRuntimeStats stats = ActorRuntimeMonitor.snapshot(profile);
            if (stats != null) {
                peakRunning = Math.max(peakRunning, stats.runningSlices());
            }
        }

        private double processCpuLoad() {
            if (bean instanceof com.sun.management.OperatingSystemMXBean sunBean) {
                return sunBean.getProcessCpuLoad();
            }
            return -1.0d;
        }

        private Sample stop() {
            running = false;
            if (thread != null) {
                thread.interrupt();
            }
            // 收尾再采一次：极短的场景可能只赶上这一拍。
            double last = processCpuLoad();
            if (last >= 0.0d) {
                maxCpuPercent = Math.max(maxCpuPercent, last * 100.0d);
            }
            sampleRunning();
            return new Sample(peakRunning, maxCpuPercent);
        }

        /**
         * 采样结果。
         */
        private record Sample(int peakRunning, double maxCpuPercent) {
        }
    }
}
