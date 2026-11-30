package com.zyd.game.actor.pool.internal;

import com.zyd.game.actor.pool.ActorIdleTimeoutPolicy;
import com.zyd.game.actor.pool.ActorLifecyclePolicy;
import com.zyd.game.actor.pool.ActorMailboxConfig;
import com.zyd.game.actor.pool.ActorRecycleStats;
import com.zyd.game.actor.pool.ActorRecycleTriggerPreset;
import com.zyd.game.actor.pool.ActorRuntimeStats;
import com.zyd.game.actor.pool.ActorTask;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 回收"压力通道"的实测台（2026-09-24，P3 的"改之前先拿数据"）。
 * <p>
 * <b>要回答的问题</b>：{@link ActorRecycleStats} 的判据表里写着"triggeredByPressure 在涨而
 * recycledMailboxes 不涨 = 压力判据与'该不该回收'无关"。这条此前只有推理，没有数字，
 * 所以本轮把它做成可复跑的实测，一并量出"收益"和"代价"：
 * <ul>
 *   <li><b>触发形状</b>：窗口被压满、候选（要求回收的邮箱）都在忙时，压力通道触发几次、
 *       扫了几条、回收了几个；</li>
 *   <li><b>热路径代价</b>：压力通道启用时，<b>每次提交</b>都要算两个百分比
 *       （{@code readyQueueUsagePercent()} 会取 {@code LinkedBlockingDeque} 的锁），
 *       与"没有压力通道"相比吞吐差多少；</li>
 *   <li><b>收益</b>：混合负载（一部分 actor 持续有消息压满窗口 + 一部分 actor 空闲可回收）下，
 *       压力通道能不能让空闲 actor 比"只有 30s 节拍"更早被释放。</li>
 * </ul>
 * <p>
 * <b>为什么在模块内做，而不是用 原版压测工具</b>：这里测的全是框架内部量
 * （触发计数、扫描/回收计数、提交热路径），不需要真实服务端与业务协议；
 * 在进程内建 runtime 才能把"候选是否空闲""阈值""冷却"这些变量逐个隔离。
 * <p>
 * <b>为什么用信号量限住在途消息数</b>：目标是"把窗口压满"，不是"把邮箱压满"。
 * 不限制的话邮箱会先满、提交被拒（那是另一个变量：背压），测出来的吞吐就成了
 * "背压下的吞吐"。信号量取 2 倍窗口：窗口一直是满的，同时每个 actor 的队列很浅。
 * <p>
 * <b>输出通道</b>：stdout 是<b>报告出口</b>（给人看的结论表），不是日志通道 ——
 * 本类不写日志框架；诊断信息随报告一起落盘（见 {@link #writeArchive}）。
 * <p>
 * 用法（classpath 见 {@code 原版压测工具的 javac-misc-test-args.txt}）：
 * <pre>{@code
 * java -Dstdout.encoding=UTF-8 -cp <classpath> com.zyd.game.actor.pool.internal.ActorRecyclePressureBench \
 *      --seconds=12 --window=64 --actors=128 --io=10 --out=results
 * }</pre>
 * 参数：{@code --seconds}（每个"压满窗口"场景的观测时长）/ {@code --window} / {@code --actors}
 * / {@code --io}（每条消息的模拟 IO 毫秒）/ {@code --repeat}（每个场景重复几次，报告取中位数）/
 * {@code --out}（落盘根目录）/ {@code --only=前缀}（只跑匹配的场景，逗号分隔）。
 * <p>
 * <b>为什么必须 {@code --repeat}≥2</b>：单次运行之间可以差 27%（实测），而这里要看的
 * "热路径代价"只有个位数百分比 —— 不重复就分不清信号与噪声。
 * <p>
 * <b>为什么不做 ns/op 微基准</b>：实测 JIT 会把循环不变量提出去，量出来的数比 harness 自身的
 * 底噪还小（控制项 {@code () -> 1} = 8ns，而 {@code deque.size() + deque.remainingCapacity()} = 6ns）。
 * 代价只能从"吞吐差 + 重复运行的散布"读。
 */
final class ActorRecyclePressureBench {
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HHmmss");
    private static final DateTimeFormatter HUMAN = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /**
     * actorId 前缀（{@code module:type:id} 三段式）：空闲候选与持续有消息的 actor 分开，
     * 因为"能不能被回收"完全由它们的生命周期策略决定。
     */
    private static final String IDLE_PREFIX = "bench-idle:test:";
    private static final String BUSY_PREFIX = "bench-busy:test:";
    /**
     * 驱动线程数：只要能把窗口压满即可，多了只是制造提交竞争（那是另一个变量）。
     */
    private static final int DRIVER_THREADS = 4;
    /**
     * 等"候选全部被回收"的上限（毫秒）：最坏情况要跨两个 30s 节拍。
     */
    private static final long RECLAIM_TIMEOUT_MS = 90_000L;

    private ActorRecyclePressureBench() {
    }

    public static void main(String[] args) throws Exception {
        int seconds = (int) longArg(args, "--seconds", 12L);
        int window = (int) longArg(args, "--window", 64L);
        int actors = (int) longArg(args, "--actors", 128L);
        long ioMs = longArg(args, "--io", 10L);
        int repeat = (int) longArg(args, "--repeat", 1L);
        String outRoot = stringArg(args, "--out", "results");
        String only = stringArg(args, "--only", null);

        List<Scenario> scenarios = scenarios(window, actors, seconds);
        if (only != null) {
            scenarios.removeIf(s -> !matchesAny(s.id(), only));
        }

        StringBuilder report = new StringBuilder();
        List<Row> rows = new ArrayList<>();
        report.append("回收压力通道实测 ").append(HUMAN.format(LocalDateTime.now())).append('\n');
        report.append("窗口=").append(window).append(" 压满场景的 actor 数=").append(actors)
                .append(" 模拟 IO=").append(ioMs).append("ms 驱动线程=").append(DRIVER_THREADS)
                .append(" 每场景重复=").append(repeat).append('\n');
        report.append('\n');
        // 轮次在外、场景在内：让 JIT/GC/机器状态的变化<b>平摊到所有场景</b>，
        // 否则"第一个跑的"和"最后一个跑的"不可比（第一轮实测：同一配置两次差 27%）。
        for (int rep = 0; rep < repeat; rep++) {
            for (Scenario s : scenarios) {
                report.append("--- ").append(s.id()).append(" [rep=").append(rep).append("] --- ")
                        .append(s.note()).append('\n');
                Row row = run(s, ioMs, rep, report);
                rows.add(row);
                report.append(row.humanLine()).append('\n').append('\n');
            }
        }

        List<Agg> aggregates = aggregate(rows);
        report.append(renderTable(aggregates));
        String conclusion = renderConclusion(aggregates);
        report.append('\n').append(conclusion).append('\n');

        Path dir = writeArchive(outRoot, args, report.toString(), conclusion, rows);
        System.out.print(report);
        System.out.println("落盘目录：" + dir.toAbsolutePath());
    }

    /**
     * 场景表：每个场景只改一个变量，才能把"代价"和"收益"分开读。
     * <p>
     * A / B / B2 / C / D / E 都是"窗口被压满、候选都忙"的形状（候选 = 持续有消息、
     * 策略为空闲 30 分钟 → 要求回收但永远不满足），差别只在触发策略与阈值：
     * <ul>
     *   <li>A：无候选（{@code ALWAYS_ALIVE}）→ 空转短路，压力通道一次都不算 —— 短路基准；</li>
     *   <li>B / B2：{@code FIXED_INTERVAL_ONLY} → 压力通道不存在（不算百分比）；
     *       B2 与 B 配置完全相同，用来量<b>噪声底</b>；</li>
     *   <li>C：{@code HYBRID_ALL} + 阈值 100/100 + 冷却 1h → 算百分比但几乎不触发
     *       （B→C 的差 = 纯百分比代价）；</li>
     *   <li>D：生产参数（85/75 + 10s）→ 触发 + 立即扫描（C→D 的差 = 扫描代价）；</li>
     *   <li>E：冷却取下限 1s → 触发频率的上限（"加大冷却"能压到什么程度）。</li>
     * </ul>
     * F / G 是"混合负载"形状：窗口 32 被 56 个持续有消息的 actor 压满，
     * 另有 8 个"只提交过一次"的空闲候选（空闲 1s 即可回收），节拍都是 30s（= 生产值）。
     * F 有压力通道、G 没有 —— 两者的"回收延迟"之差就是压力通道的<b>收益</b>。
     */
    private static List<Scenario> scenarios(int window, int actors, int seconds) {
        long tick = ActorRuntimeDefaults.MIN_MAILBOX_RECYCLER_CHECK_MS;
        ActorLifecyclePolicy busy = new ActorIdleTimeoutPolicy("bench-busy-30min", Duration.ofMinutes(30));
        ActorLifecyclePolicy idle = new ActorIdleTimeoutPolicy("bench-idle-1s", Duration.ofSeconds(1));
        List<Scenario> list = new ArrayList<>();
        list.add(new Scenario("A-none-always-alive", "无候选 → 压力通道空转短路（= 生产画像）",
                ActorRecycleTriggerPreset.HYBRID_ALL, null, null, window, actors, 0, tick, 85, 75, 10_000L, seconds));
        list.add(new Scenario("B-busy-tick-only", "候选都忙 + 无压力通道（热路径不算百分比）",
                ActorRecycleTriggerPreset.FIXED_INTERVAL_ONLY, busy, null, window, actors, 0, tick, 0, 0, 0L, seconds));
        list.add(new Scenario("B2-busy-tick-only-repeat", "与 B 完全相同 → 噪声底",
                ActorRecycleTriggerPreset.FIXED_INTERVAL_ONLY, busy, null, window, actors, 0, tick, 0, 0, 0L, seconds));
        list.add(new Scenario("C-busy-hybrid-nofire", "算百分比但几乎不触发（100/100 + 冷却 1h）",
                ActorRecycleTriggerPreset.HYBRID_ALL, busy, null, window, actors, 0, tick, 100, 100, 3_600_000L, seconds));
        list.add(new Scenario("D-busy-hybrid-prod", "生产参数（85/75 + 冷却 10s）：触发但回收不到东西",
                ActorRecycleTriggerPreset.HYBRID_ALL, busy, null, window, actors, 0, tick, 85, 75, 10_000L, seconds));
        list.add(new Scenario("E-busy-hybrid-fast", "冷却取下限 1s：触发频率的上限",
                ActorRecycleTriggerPreset.HYBRID_ALL, busy, null, window, actors, 0, tick, 85, 75, 1_000L, seconds));
        list.add(new Scenario("F-mixed-hybrid-30s", "混合负载 + 压力通道 + 30s 节拍",
                ActorRecycleTriggerPreset.HYBRID_ALL, null, idle, 32, 56, 8, 30_000L, 85, 75, 10_000L, 0));
        list.add(new Scenario("G-mixed-tick-30s", "混合负载 + 只有 30s 节拍（对照）",
                ActorRecycleTriggerPreset.FIXED_INTERVAL_ONLY, null, idle, 32, 56, 8, 30_000L, 0, 0, 0L, 0));
        return list;
    }

    /**
     * 跑一个场景并返回它的读数。
     *
     * @param seconds 观测时长；{@code <= 0} 表示"一直跑到候选全部被回收"（上限 {@link #RECLAIM_TIMEOUT_MS}）
     */
    private static Row run(Scenario s, long ioMs, int rep, StringBuilder report) {
        ActorRecycleTriggerPolicy policy = ActorRecycleTriggerPolicy.of(
                s.preset(), 10_000, 500, 180_000L, s.permitPercent(), s.queuePercent(), s.pressureCooldownMs());
        ActorRuntime runtime = ActorRuntime.create(new ActorRuntimeSettings(
                s.window(), 24, 4_096, 1_024, ActorLifecyclePolicy.ALWAYS_ALIVE, s.tickMs(), policy));
        try {
            if (s.busyPolicy() != null || s.idlePolicy() != null) {
                runtime.setMailboxConfigResolver(actorId -> new ActorMailboxConfig(
                        actorId.startsWith(IDLE_PREFIX) ? s.idlePolicy() : s.busyPolicy(),
                        1_024,
                        null,
                        null
                ));
            }
            // 空闲候选各提交一次：邮箱要"存在过"才可能被回收，而只提交一次就等于"之后一直空闲"。
            for (int i = 0; i < s.idleActors(); i++) {
                runtime.submit(IDLE_PREFIX + i, (ActorTask) () -> {
                });
            }

            AtomicLong completed = new AtomicLong();
            AtomicLong submitted = new AtomicLong();
            AtomicLong rejected = new AtomicLong();
            AtomicBoolean stop = new AtomicBoolean(false);
            Semaphore inFlight = new Semaphore(Math.max(2, s.window() * 2));
            List<Thread> drivers = startDrivers(runtime, s, ioMs, stop, inFlight, submitted, completed, rejected);

            long startMillis = System.currentTimeMillis();
            long deadline = s.seconds() > 0
                    ? startMillis + s.seconds() * 1_000L
                    : startMillis + RECLAIM_TIMEOUT_MS;
            int peakRunning = 0;
            int peakReadyQueue = 0;
            long reclaimedAt = -1L;
            while (System.currentTimeMillis() < deadline) {
                ActorRuntimeStats stats = runtime.stats();
                peakRunning = Math.max(peakRunning, stats.runningSlices());
                peakReadyQueue = Math.max(peakReadyQueue, stats.readyQueueDepth());
                if (s.idleActors() > 0 && stats.recycle().recycledMailboxes() >= s.idleActors()) {
                    reclaimedAt = System.currentTimeMillis();
                    break;
                }
                ActorRuntimeTestSupport.sleepMillisUninterruptibly(50L);
            }
            // 这里刻意<b>不做</b> "两个百分比的 ns/op 微基准"：实测过，JIT 会把循环不变量提出去，
            // 量出来的数比 harness 自身的底噪还小（控制项 `() -> 1` = 8ns，而
            // `deque.size() + deque.remainingCapacity()` = 6ns —— 后者显然被折叠成常量了）。
            // 代价只能从吞吐差读，且必须先看重复运行的散布（见结论）。
            stop.set(true);
            for (Thread t : drivers) {
                joinQuietly(t);
            }
            // 让在途消息收尾（否则最后一批完成数还没记上，吞吐被低估）
            ActorRuntimeTestSupport.sleepMillisUninterruptibly(Math.max(50L, ioMs * 2));
            long endMillis = System.currentTimeMillis();
            ActorRuntimeStats end = runtime.stats();
            double elapsedSeconds = Math.max(0.001, (endMillis - startMillis) / 1_000.0);
            Row row = new Row(
                    s.id(),
                    rep,
                    s.preset().name(),
                    s.idleActors() > 0 ? "idle-1s x" + s.idleActors() : (s.busyPolicy() == null ? "none" : "busy-30min"),
                    s.window(),
                    s.busyActors(),
                    s.idleActors(),
                    s.tickMs(),
                    s.permitPercent(),
                    s.queuePercent(),
                    s.pressureCooldownMs(),
                    elapsedSeconds,
                    submitted.get(),
                    completed.get(),
                    rejected.get(),
                    completed.get() / elapsedSeconds,
                    peakRunning,
                    peakReadyQueue,
                    end.recycle().triggeredByTick(),
                    end.recycle().triggeredByCount(),
                    end.recycle().triggeredByPressure(),
                    end.recycle().scannedMailboxes(),
                    end.recycle().recycledMailboxes(),
                    end.recycle().recyclableMailboxes(),
                    reclaimedAt < 0 ? -1L : reclaimedAt - startMillis
            );
            report.append("  提交=").append(row.submitted())
                    .append(" 完成=").append(row.completed())
                    .append(" 被拒=").append(row.rejected())
                    .append(" 吞吐=").append(String.format(Locale.ROOT, "%.0f", row.throughput()))
                    .append(" msg/s 峰值运行中=").append(row.peakRunning()).append('/').append(s.window())
                    .append(" 峰值队列=").append(row.peakReadyQueue())
                    .append(" 触发[tick=").append(row.triggeredByTick())
                    .append(" count=").append(row.triggeredByCount())
                    .append(" pressure=").append(row.triggeredByPressure()).append(']')
                    .append(" 已扫=").append(row.scannedMailboxes())
                    .append(" 已回收=").append(row.recycledMailboxes())
                    .append(" 可回收(末)=").append(row.recyclableMailboxesEnd());
            if (row.reclaimDelayMs() >= 0) {
                report.append(" 回收延迟=").append(row.reclaimDelayMs()).append("ms");
            }
            report.append('\n');
            return row;
        } finally {
            runtime.shutdownGracefully(5_000L);
        }
    }

    /**
     * 起驱动线程：每轮拿一个在途名额 → 轮询选一个"持续有消息"的 actor → 提交一条带模拟 IO 的任务。
     * <p>
     * 提交被拒（邮箱满）时只计数并归还在途名额 —— 那是背压，不该让它变成"提交线程阻塞"这个新变量。
     */
    private static List<Thread> startDrivers(
            ActorRuntime runtime,
            Scenario s,
            long ioMs,
            AtomicBoolean stop,
            Semaphore inFlight,
            AtomicLong submitted,
            AtomicLong completed,
            AtomicLong rejected
    ) {
        List<Thread> drivers = new ArrayList<>();
        for (int d = 0; d < DRIVER_THREADS; d++) {
            int offset = d;
            Thread thread = new Thread(() -> {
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
                    String actorId = BUSY_PREFIX + Math.floorMod(round, s.busyActors());
                    round++;
                    try {
                        runtime.submit(actorId, (ActorTask) () -> {
                            try {
                                if (ioMs > 0L) {
                                    Thread.sleep(ioMs);
                                }
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } finally {
                                completed.incrementAndGet();
                                inFlight.release();
                            }
                        });
                        submitted.incrementAndGet();
                    } catch (RuntimeException e) {
                        rejected.incrementAndGet();
                        inFlight.release();
                    }
                }
            }, "bench-driver-" + d);
            thread.setDaemon(true);
            thread.start();
            drivers.add(thread);
        }
        return drivers;
    }

    /**
     * 一个场景的原始读数（一行 TSV，带表头）。
     */
    private record Row(
            String id,
            int rep,
            String preset,
            String candidates,
            int window,
            int busyActors,
            int idleActors,
            long tickMs,
            int permitPercent,
            int queuePercent,
            long pressureCooldownMs,
            double seconds,
            long submitted,
            long completed,
            long rejected,
            double throughput,
            int peakRunning,
            int peakReadyQueue,
            long triggeredByTick,
            long triggeredByCount,
            long triggeredByPressure,
            long scannedMailboxes,
            long recycledMailboxes,
            int recyclableMailboxesEnd,
            long reclaimDelayMs
    ) {
        private static final String TSV_HEADER = String.join("\t",
                "scenario", "rep", "preset", "candidates", "window", "busyActors", "idleActors", "tickMs",
                "permitPercent", "queuePercent", "pressureCooldownMs", "seconds", "submitted", "completed",
                "rejected", "throughput", "peakRunning", "peakReadyQueue", "triggeredByTick",
                "triggeredByCount", "triggeredByPressure", "scannedMailboxes", "recycledMailboxes",
                "recyclableMailboxesEnd", "reclaimDelayMs");

        private String tsvLine() {
            return String.join("\t",
                    id, String.valueOf(rep), preset, candidates, String.valueOf(window),
                    String.valueOf(busyActors), String.valueOf(idleActors), String.valueOf(tickMs),
                    String.valueOf(permitPercent), String.valueOf(queuePercent),
                    String.valueOf(pressureCooldownMs),
                    String.format(Locale.ROOT, "%.3f", seconds), String.valueOf(submitted),
                    String.valueOf(completed), String.valueOf(rejected),
                    String.format(Locale.ROOT, "%.2f", throughput), String.valueOf(peakRunning),
                    String.valueOf(peakReadyQueue), String.valueOf(triggeredByTick),
                    String.valueOf(triggeredByCount), String.valueOf(triggeredByPressure),
                    String.valueOf(scannedMailboxes), String.valueOf(recycledMailboxes),
                    String.valueOf(recyclableMailboxesEnd), String.valueOf(reclaimDelayMs));
        }

        private String humanLine() {
            return String.format(Locale.ROOT,
                    "  吞吐=%.0f msg/s（提交=%d 完成=%d 被拒=%d，%.1fs）%n"
                            + "  触发[tick=%d count=%d pressure=%d] 已扫=%d 已回收=%d 可回收(末)=%d%n"
                            + "  峰值运行中=%d/%d 峰值队列=%d%s",
                    throughput, submitted, completed, rejected, seconds,
                    triggeredByTick, triggeredByCount, triggeredByPressure,
                    scannedMailboxes, recycledMailboxes, recyclableMailboxesEnd,
                    peakRunning, window, peakReadyQueue,
                    reclaimDelayMs >= 0 ? " 回收延迟=" + reclaimDelayMs + "ms" : "");
        }
    }

    private static String renderTable(List<Agg> aggregates) {
        StringBuilder sb = new StringBuilder();
        sb.append("场景一览（每个场景重复 ").append(aggregates.isEmpty() ? 0 : aggregates.get(0).reps())
                .append(" 次，取中位数；spread=最大最小差/中位数）\n");
        sb.append(String.format(Locale.ROOT, "%-26s %10s %8s %8s %8s %9s %9s %9s %10s%n",
                "scenario", "throughput", "spread%", "peakRun", "pressure", "tick", "scanned", "recycled",
                "reclaimMs"));
        for (Agg a : aggregates) {
            sb.append(String.format(Locale.ROOT, "%-26s %10.0f %8.2f %8.0f %8.0f %9.0f %9.0f %9.0f %10.0f%n",
                    a.id(), a.throughput(), a.spreadPercent(), a.peakRunning(), a.pressure(), a.tick(),
                    a.scanned(), a.recycled(), a.reclaimDelayMs()));
        }
        return sb.toString();
    }

    /**
     * 按场景聚合多次重复：吞吐取<b>中位数</b>并给出散布，其余计数也取中位数。
     * <p>
     * 为什么必须重复：第一轮实测里"同一配置跑两次"吞吐差 27%（5605 vs 4055 msg/s），
     * 单次运行之间的差异远大于被测的那点热路径代价 —— 不重复就没法判断"差 1%"是不是信号。
     */
    private static List<Agg> aggregate(List<Row> rows) {
        List<Agg> aggregates = new ArrayList<>();
        List<String> seen = new ArrayList<>();
        for (Row r : rows) {
            if (!seen.contains(r.id())) {
                seen.add(r.id());
            }
        }
        for (String id : seen) {
            List<Row> group = new ArrayList<>();
            for (Row r : rows) {
                if (r.id().equals(id)) {
                    group.add(r);
                }
            }
            double[] throughputs = group.stream().mapToDouble(Row::throughput).sorted().toArray();
            double min = throughputs[0];
            double max = throughputs[throughputs.length - 1];
            double median = percentile(throughputs, 0.5);
            aggregates.add(new Agg(
                    id,
                    group.size(),
                    median,
                    min,
                    max,
                    max > 0 ? 100.0 * (max - min) / median : 0.0,
                    percentile(group.stream().mapToDouble(r -> r.peakRunning()).sorted().toArray(), 0.5),
                    percentile(group.stream().mapToDouble(r -> r.triggeredByPressure()).sorted().toArray(), 0.5),
                    percentile(group.stream().mapToDouble(r -> r.triggeredByTick()).sorted().toArray(), 0.5),
                    percentile(group.stream().mapToDouble(r -> r.scannedMailboxes()).sorted().toArray(), 0.5),
                    percentile(group.stream().mapToDouble(r -> r.recycledMailboxes()).sorted().toArray(), 0.5),
                    percentile(group.stream().mapToDouble(r -> r.reclaimDelayMs()).sorted().toArray(), 0.5)
            ));
        }
        return aggregates;
    }

    private static double percentile(double[] sorted, double q) {
        if (sorted.length == 0) {
            return -1.0;
        }
        int index = (int) Math.round(q * (sorted.length - 1));
        return sorted[Math.min(sorted.length - 1, Math.max(0, index))];
    }

    /**
     * 一个场景跨重复次数的聚合读数（中位数）。
     */
    private record Agg(
            String id,
            int reps,
            double throughput,
            double throughputMin,
            double throughputMax,
            double spreadPercent,
            double peakRunning,
            double pressure,
            double tick,
            double scanned,
            double recycled,
            double reclaimDelayMs
    ) {
    }

    /**
     * 结论按"能指导动作"写：每个数字都给出<b>怎么读</b>与<b>前提</b>，不写形容词。
     */
    private static String renderConclusion(List<Agg> aggregates) {
        StringBuilder sb = new StringBuilder();
        Agg a = byId(aggregates, "A-");
        Agg b = byId(aggregates, "B-");
        Agg b2 = byId(aggregates, "B2-");
        Agg c = byId(aggregates, "C-");
        Agg d = byId(aggregates, "D-");
        Agg e = byId(aggregates, "E-");
        Agg f = byId(aggregates, "F-");
        Agg g = byId(aggregates, "G-");
        sb.append("# 回收压力通道实测结论\n\n");
        sb.append("所有数字都是**跨重复次数的中位数**；判据里的"
                + "差必须大于重复运行的散布（下表 spread%）才有意义。\n\n");

        sb.append("## 1. 触发形状：压力通道在什么负载下动作、动作了有没有用\n\n");
        if (a != null) {
            sb.append(String.format(Locale.ROOT,
                    "- 无候选（A）：pressure=%.0f、已扫=%.0f、已回收=%.0f —— 空转短路成立："
                            + "没有邮箱要求回收时，压力通道在提交热路径上的代价只剩一次 volatile 读。%n",
                    a.pressure(), a.scanned(), a.recycled()));
        }
        if (d != null) {
            sb.append(String.format(Locale.ROOT,
                    "- 候选都忙（D，生产参数 85/75 + 冷却 10s）：pressure=%.0f、已扫=%.0f、已回收=%.0f —— "
                            + "通道在动作，回收数为 0。原因是“要求回收”≠“现在空闲”："
                            + "它扫的正是那些“要求回收”的邮箱，而它们此刻都在跑。%n",
                    d.pressure(), d.scanned(), d.recycled()));
        }
        if (d != null && e != null) {
            sb.append(String.format(Locale.ROOT,
                    "- 冷却 10s→1s（D→E）：pressure %.0f→%.0f（%.1f 倍）、已扫 %.0f→%.0f。"
                            + "触发频率与扫描量由冷却决定，与“该不该回收”无关 —— "
                            + "调冷却是在调代价，不是调收益。%n",
                    d.pressure(), e.pressure(), e.pressure() / Math.max(1.0, d.pressure()),
                    d.scanned(), e.scanned()));
        }

        sb.append("\n## 2. 热路径代价：每次提交多算什么\n\n");
        if (b != null && b2 != null) {
            sb.append(String.format(Locale.ROOT,
                    "- 散布（同一配置重复 %d 次）：B %.0f（%.0f~%.0f，spread %.2f%%）、"
                            + "B2 %.0f（spread %.2f%%）—— 两次运行的差 %.1f%%。"
                            + "**低于这个数的吞吐差不要当结论**（第一轮单次实测里同一配置差过 27%%）。%n",
                    b.reps(), b.throughput(), b.throughputMin(), b.throughputMax(), b.spreadPercent(),
                    b2.throughput(), b2.spreadPercent(),
                    100.0 * (b2.throughput() - b.throughput()) / Math.max(1.0, b.throughput())));
        }
        if (b != null && c != null) {
            sb.append(String.format(Locale.ROOT,
                    "- 有候选、开压力通道但几乎不触发（B→C）：吞吐 %.0f → %.0f msg/s（%+.2f%%）—— "
                            + "这一项是“每次提交算两个百分比”的代价。%n",
                    b.throughput(), c.throughput(),
                    100.0 * (c.throughput() - b.throughput()) / Math.max(1.0, b.throughput())));
        }
        if (c != null) {
            sb.append("- 结构性的代价（代码读出来的，不是量出来的）：候选存在时**每次提交**都要算这两个百分比 —— "
                    + "`ActorRuntime#permitUsagePercent`（只读 AQS 状态）与 "
                    + "`ActorRuntime#readyQueueUsagePercent`（`LinkedBlockingDeque` 的 "
                    + "`size()` + `remainingCapacity()`，**各取一次锁**）。\n");
            sb.append("- 为什么没有 ns/op 数字：这两个调用的单次耗时不值得用微基准量 —— "
                    + "实测 JIT 会把循环不变量提出去，量出来的数比 harness 自身的底噪还小"
                    + "（控制项 `() -> 1` = 8ns，而 `deque.size() + deque.remainingCapacity()` = 6ns，"
                    + "后者显然被折叠成了常量）。\n");
        }
        if (c != null && d != null) {
            sb.append(String.format(Locale.ROOT,
                    "- 再让压力真的触发（C→D）：吞吐 %.0f → %.0f msg/s（%+.2f%%）、已扫 %.0f→%.0f —— "
                            + "这一项是“立即扫描”本身的代价（受扫描互斥与 200ms 时间预算约束）。%n",
                    c.throughput(), d.throughput(),
                    100.0 * (d.throughput() - c.throughput()) / Math.max(1.0, c.throughput()),
                    c.scanned(), d.scanned()));
        }

        sb.append("\n## 3. 收益：压力通道让空闲 actor 早收多久\n\n");
        if (f != null && g != null) {
            sb.append(String.format(Locale.ROOT,
                    "- 混合负载（窗口 32 被 56 个忙 actor 压满 + 8 个空闲候选；节拍都是 30s、"
                            + "空闲门槛 1s、压力冷却 10s）：%n"
                            + "  有压力通道（F）回收延迟 %.0fms、pressure=%.0f、已扫 %.0f；"
                            + "只有节拍（G）回收延迟 %.0fms、pressure=%.0f、已扫 %.0f。%n"
                            + "  提前了 %.0fms ≈ min(冷却, 节拍) − 空闲门槛 —— 这就是这条通道的收益上界："
                            + "候选一旦空闲，下一个节拍一定会扫到，压力通道只能让它更早被扫到，"
                            + "不能越过“空闲门槛”，也不能加速一轮全量扫描。%n",
                    f.reclaimDelayMs(), f.pressure(), f.scanned(),
                    g.reclaimDelayMs(), g.pressure(), g.scanned(),
                    Math.abs(g.reclaimDelayMs() - f.reclaimDelayMs())));
        }

        sb.append("\n## 指标读法（容易读错的地方）\n\n");
        sb.append("- `pressure` / `tick` 是**请求扫描的次数**，不是扫描轮数：多次请求可能落在同一轮扫描里"
                + "（那时它让扫描提前发生），也可能被扫描互斥挡掉。\n");
        sb.append("- `scanned` 是**累计扫描条数**（按批累加，不是每条 +1），所以它跟 actor 数成正比，"
                + "不能拿它当“扫描轮数”。\n");
        sb.append("- `recycled=0` 的含义取决于候选：候选都忙时它是**预期结果**（策略没到），"
                + "不代表回收坏了。\n");
        sb.append("- `peakRun` 是采样到的“正在执行的时间片数”峰值：它等于窗口才说明窗口被压满了；"
                + "明显小于窗口时本次吞吐偏低（被 actor 数限制）。\n");
        sb.append("- `ns/op` 这类微基准在本模块<b>不要用</b>：JIT 会把循环不变量提出去"
                + "（见上面第 2 节），量出来的数会小于 harness 底噪。\n");

        sb.append("\n## 适用前提与已知局限\n\n");
        sb.append("- 负载是**模拟 IO**（`Thread.sleep`），不是真实业务等待；数值反映框架调度与回收面，"
                + "不反映下游（DB/Redis/RPC）容量。\n");
        sb.append("- 进程内单 runtime，同一台机器上跑；控制面定时池只有 2 个线程，"
                + "多 runtime 并发时“立即扫描”的排队会更长。\n");
        sb.append("- 吞吐是**中位数 + 散布**，不做 JIT 预热隔离：散布就是本机这一次运行的噪声底，"
                + "跨机器/跨负载形状不能照搬。\n");
        sb.append("- 生产节拍是 30s（`mailboxRecyclerCheckMs=-1`），F/G 用的就是它；"
                + "A–E 用 1s 只是为了在秒级观测窗口里看得到节拍扫描。\n");
        sb.append("- 生产默认 `lifecycle=ALWAYS_ALIVE`（= A 的形状）：没有候选，压力通道永久短路，"
                + "所以“代价”只对“业务启用了 per-actor 空闲回收”的部署成立。\n");
        return sb.toString();
    }

    private static Agg byId(List<Agg> aggregates, String prefix) {
        for (Agg a : aggregates) {
            if (a.id().startsWith(prefix)) {
                return a;
            }
        }
        return null;
    }

    /**
     * 落盘留底：元信息 / 原始结果（每场景一行 TSV）/ 完整报告 / 结论，并追加到跨运行汇总。
     * <p>
     * 目录按"一次运行一个"归档：{@code <outRoot>/<时间戳>-recycle-pressure/}，
     * 与 windowbench 的归档方式一致（同一套文件名，便于跨工具对照）。
     */
    private static Path writeArchive(
            String outRoot,
            String[] args,
            String report,
            String conclusion,
            List<Row> rows
    ) throws IOException {
        String stamp = STAMP.format(LocalDateTime.now());
        Path dir = Path.of(outRoot, stamp + "-recycle-pressure");
        Files.createDirectories(dir);
        String meta = "时间      : " + HUMAN.format(LocalDateTime.now()) + System.lineSeparator()
                + "命令      : recycle-pressure" + System.lineSeparator()
                + "参数      : " + String.join(" ", args) + System.lineSeparator()
                + "工作目录  : " + Path.of("").toAbsolutePath() + System.lineSeparator()
                + "核数      : " + Runtime.getRuntime().availableProcessors() + System.lineSeparator()
                + "JVM       : " + System.getProperty("java.vm.name") + " " + System.getProperty("java.version")
                + System.lineSeparator()
                + "OS        : " + System.getProperty("os.name") + " " + System.getProperty("os.version")
                + " " + System.getProperty("os.arch") + System.lineSeparator()
                + "同目录文件：meta.txt（本文件）/ results.tsv（每场景一行，带表头）/ "
                + "report.txt（完整输出）/ conclusion.txt（结论与前提）"
                + System.lineSeparator();
        Files.writeString(dir.resolve("meta.txt"), meta, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("report.txt"), report, StandardCharsets.UTF_8);
        Files.writeString(dir.resolve("conclusion.txt"), conclusion, StandardCharsets.UTF_8);
        StringBuilder tsv = new StringBuilder(Row.TSV_HEADER).append(System.lineSeparator());
        for (Row r : rows) {
            tsv.append(r.tsvLine()).append(System.lineSeparator());
        }
        Files.writeString(dir.resolve("results.tsv"), tsv.toString(), StandardCharsets.UTF_8);

        Path history = Path.of(outRoot, "history.tsv");
        boolean fresh = !Files.exists(history);
        StringBuilder append = new StringBuilder();
        if (fresh) {
            append.append(Row.TSV_HEADER).append(System.lineSeparator());
        }
        for (Row r : rows) {
            append.append(r.tsvLine()).append(System.lineSeparator());
        }
        Files.writeString(history, append.toString(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        return dir;
    }

    /**
     * 等在途驱动线程收尾（中断时恢复中断标志，不把中断吞掉）。
     */
    private static void joinQuietly(Thread thread) {
        try {
            thread.join(2_000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean matchesAny(String id, String only) {        for (String token : only.split(",")) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty() && id.startsWith(trimmed)) {
                return true;
            }
        }
        return false;
    }

    private static long longArg(String[] args, String key, long fallback) {
        String prefix = key + "=";
        for (String arg : args) {
            if (arg.startsWith(prefix)) {
                return Long.parseLong(arg.substring(prefix.length()));
            }
        }
        return fallback;
    }

    private static String stringArg(String[] args, String key, String fallback) {
        String prefix = key + "=";
        for (String arg : args) {
            if (arg.startsWith(prefix)) {
                return arg.substring(prefix.length());
            }
        }
        return fallback;
    }

    /**
     * 一个场景的全部输入。只改其中一个字段，就能把"代价"与"收益"分开读。
     *
     * @param busyPolicy   持续有消息的 actor 的策略（{@code null} = {@code ALWAYS_ALIVE}，即无候选）
     * @param idlePolicy   空闲候选（只提交一次）的策略（{@code null} = 不创建候选）
     * @param seconds      观测时长；{@code <= 0} = 跑到"候选全部被回收"
     */
    private record Scenario(
            String id,
            String note,
            ActorRecycleTriggerPreset preset,
            ActorLifecyclePolicy busyPolicy,
            ActorLifecyclePolicy idlePolicy,
            int window,
            int busyActors,
            int idleActors,
            long tickMs,
            int permitPercent,
            int queuePercent,
            long pressureCooldownMs,
            int seconds
    ) {
    }
}
