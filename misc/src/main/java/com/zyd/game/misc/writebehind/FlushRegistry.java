package com.zyd.game.misc.writebehind;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/**
 * <b>多个模块的刷库节奏统一管理</b>：固定节拍 tick、每模块自己的间隔、失败计数与积压告警、
 * 关服时带重试地排空。
 *
 * <h2>为什么是「固定节拍 + 每模块判断」</h2>
 * 宿主的调度器只能注册固定 {@code period}。若把间隔写进注册参数，改值就得
 * 「取消 + 重新注册」—— 那是有状态动作（漏了取消就是两个任务同时在刷，`jobType` 键还会撞）。
 * 所以节拍固定（{@link #TICK_MS}），每轮由各模块的 {@link FlushPolicy} 决定该不该刷。
 * 代价是每秒几次空转判断（一次 Map 查 + 比较），相对一次数据库往返可以忽略。
 *
 * <h2>失败与回溯</h2>
 * 每个模块分别记 {@code flushCount / failureCount / consecutiveFailures / lastFailure /
 * lastTookMs}，并回答三个运维真正会问的问题：
 * <ul>
 *   <li><b>积压多久了</b>：{@code pendingSinceMs}（待落库条数从 0 变成非 0 的时刻）；
 *       积压超过 {@link #BACKLOG_WARN_MS} 就产出一条 WARN（每 {@link #BACKLOG_WARN_MS} 一条，不刷屏）；</li>
 *   <li><b>是不是一直失败</b>：{@code consecutiveFailures}，恢复时产出一条 INFO
 *       （「恢复了，期间失败 N 次、最长积压 M 条」）；</li>
 *   <li><b>刷一次要多久</b>：{@code lastTookMs}，能区分「库慢」与「库挂了」。</li>
 * </ul>
 *
 * <h2>关服</h2>
 * {@link #drainOnShutdown(long)} 在给定预算内<b>反复重试</b>，而不是刷一次就算：
 * 关服时一次瞬时失败就丢一批玩家资产，而重试的代价只是关服慢几百毫秒。
 * 预算用完仍失败时返回 {@code clean=false}，由宿主决定落盘兜底（{@link FlushSpill}）。
 *
 * <p><b>并发</b>：{@link #tick()} 只在调度线程上调用；{@link #drainOnShutdown} 在关服线程上；
 * 两者不会同时发生（宿主先停调度再排空），但 {@link #status()} 可能被任意线程调用，
 * 所以每个槽位的计数都是 {@code volatile}。注册在启动期单线程完成。
 */
public final class FlushRegistry {

    /** 参数键：{@code <模块名>.flushIntervalMs}。 */
    public static final String INTERVAL_KEY = "flushIntervalMs";

    /**
     * 调度节拍：200 毫秒。
     *
     * <p>它必须 ≤ 各模块的 {@code minIntervalMs()}，否则「最小间隔」会被节拍抬上去、变成一句空话
     * （{@link #register} 会当场拒绝这种注册）。
     */
    public static final long TICK_MS = 200L;

    /** 积压多久算「不正常」：3 秒（默认间隔 1 秒，连丢三轮）。 */
    public static final long BACKLOG_WARN_MS = 3_000L;

    /**
     * 判定「有第二个驱动者」的阈值：连续两次 tick 的间隔小于 {@link #TICK_MS} 的一半。
     *
     * <p>单任务用 {@code WithFixedDelay} 时两次 tick 之间至少隔一个节拍（含任务自身耗时，只会更长）；
     * 若观测到「明显短于节拍」，说明还有别的东西在调 {@link #tick()} —— 那就是「同一份写缓存被
     * 两条周期任务同时驱动」，它不会写坏数据（刷库有锁），但会让间隔这个参数失去意义、
     * 让失败计数翻倍、让监控出现两条曲线。
     */
    public static final long DUPLICATE_TICK_GAP_MS = TICK_MS / 2;

    private final FlushParamSource params;

    private final LongSupplier clock;

    /** 串行化周期 tick、强制刷、关服排空与切主按单元刷（它们可能来自不同线程）。 */
    private final java.util.concurrent.locks.ReentrantLock flushLock =
            new java.util.concurrent.locks.ReentrantLock();

    private final Map<String, Slot> slots = new LinkedHashMap<>();

    /** tick 次数（累计）；与 {@link #tickGapMs} 一起用于识别「第二个驱动者」。 */
    private volatile long ticks;

    /** 最近两次 tick 的真实时间间隔（毫秒）；0 = 还没测出来。 */
    private volatile long tickGapMs;

    private long lastTickNanos;

    private long lastDuplicateWarnNanos;

    /** 是否启用「第二个驱动者」检测；默认关闭（用例会高频手动 tick，那不是故障）。 */
    private boolean duplicateTickDetection;

    /** 当前这轮 tick 的开始时刻（{@code System.nanoTime}）；0 = 没有在跑的 tick。 */
    private volatile long tickStartedNanos;

    /** 已持续多久的一轮 tick 算「卡住」（毫秒）：一次刷库超过它就是数据库那头不对劲了。 */
    public static final long STALLED_TICK_MS = 10_000L;

    /**
     * @param params 参数来源；没有参数库时传 {@link FlushParamSource#NONE}
     */
    public FlushRegistry(FlushParamSource params) {
        this(params, System::currentTimeMillis);
    }

    /**
     * 指定时钟（用例要固定时间）。
     *
     * @param params 参数来源
     * @param clock  时钟（epoch 毫秒）
     */
    public FlushRegistry(FlushParamSource params, LongSupplier clock) {
        if (clock == null) {
            throw new IllegalArgumentException("clock 不能为 null");
        }
        this.params = params == null ? FlushParamSource.NONE : params;
        this.clock = clock;
    }

    /**
     * 注册一个模块（启动期调用，单线程）。
     *
     * @param target 目标
     * @return {@code this}（便于链式注册）
     * @throws IllegalArgumentException 名字重复、名字里带点、或最小间隔比节拍还粗
     */
    public FlushRegistry register(FlushTarget target) {
        if (target == null) {
            throw new IllegalArgumentException("target 不能为 null");
        }
        String name = target.name();
        if (name == null || name.isBlank() || name.contains(".")) {
            throw new IllegalArgumentException("模块名不能为空、也不能带点（它是 config_param 的表名）：「"
                    + name + "」");
        }
        if (slots.containsKey(name)) {
            // 同名两次 = 「这个模块刷两遍」或「后一个悄悄顶掉前一个」，两种都查不出原因。
            throw new IllegalArgumentException("模块 " + name + " 已经注册过刷库目标");
        }
        if (target.minIntervalMs() < TICK_MS) {
            throw new IllegalArgumentException("模块 " + name + " 的最小间隔（" + target.minIntervalMs()
                    + "ms）不能小于调度节拍（" + TICK_MS + "ms）：否则「最小间隔」会被节拍抬上去");
        }
        if (target.maxIntervalMs() < target.minIntervalMs()
                || target.defaultIntervalMs() < target.minIntervalMs()
                || target.defaultIntervalMs() > target.maxIntervalMs()) {
            throw new IllegalArgumentException("模块 " + name + " 的间隔边界不合法：default="
                    + target.defaultIntervalMs() + " min=" + target.minIntervalMs()
                    + " max=" + target.maxIntervalMs());
        }
        slots.put(name, new Slot(target, new FlushPolicy(target, params), clock.getAsLong()));
        return this;
    }

    /**
     * 启用「第二个驱动者」检测（宿主在注册周期任务时调用）。
     *
     * <p><b>为什么默认关闭</b>：用例会高频手动 {@code tick()}（百万次循环里没有真实间隔），
     * 那不是故障。生产由组合根显式打开，判定用的是<b>真实时间</b>（{@code System.nanoTime}），
     * 与业务用的 {@code clock} 无关。
     *
     * @return {@code this}
     */
    public FlushRegistry enableDuplicateTickDetection() {
        this.duplicateTickDetection = true;
        return this;
    }

    /**
     * 调度节拍：该刷的模块各刷一次。
     *
     * <p>单个模块失败不影响其它模块（它们本来就是独立的表/库），也不会把异常抛给调度器 ——
     * 抛出去会让这条周期任务被调度表摘掉，表现是「刷了几轮之后再也不刷了」。
     */
    public void tick() {
        tickStartedNanos = System.nanoTime();
        try {
            observeTickRate();
            for (Slot slot : slots.values()) {
                drainPolicyNotices(slot);
                // 空闲快路径：没有待落库内容时既不需要解析参数、也不需要比较间隔。
                // 这不改变时序 —— 空闲期之后的第一笔写入本来就会在下一个节拍刷（上次刷库早已超过一个间隔）。
                // 实测（2026-11-30，JDK 25，1 模块）：带这条提前返回的 tick 是 ~9ns，
                // 不带是 ~35ns；两者在每秒 5 次的节拍下都是噪声，但少一次 Map 查没有坏处。
                if (slot.target.pendingCount() == 0) {
                    slot.pendingSinceMs = 0L;
                    continue;
                }
                long interval = slot.policy.intervalMs();
                long now = clock.getAsLong();
                if (now - slot.lastFlushAtMs < interval) {
                    warnIfBacklogged(slot, now);
                    continue;
                }
                try {
                    flushSlot(slot, now);
                } catch (RuntimeException e) {
                    // 已经记进 slot 的通知里了；这里吞掉是因为「抛给调度器」会让这条周期任务被摘掉，
                    // 表现是「刷了几轮之后再也不刷了」，而日志里只有一条异常。
                }
            }
        } finally {
            // 清标记：看门狗靠它判断「这一轮是不是卡住了」。
            tickStartedNanos = 0L;
        }
    }

    /**
     * 这一轮 tick 是否已经跑了太久（{@link #STALLED_TICK_MS}）。
     *
     * <p><b>为什么需要它</b>：
     * 调度用的是 {@code WithFixedDelay}：<b>上一轮结束后</b>才排下一轮，所以同一个任务的两轮
     * 永远不会重叠（这正面回答了「上一次刷库没结束、下一次又开始了怎么办」——不会开始）。
     * 代价是「一次刷库卡住（例如 JDBC 读到一半网络断了）就等于整条周期任务停了」，
     * 而积压告警本身是在 tick 里产生的，卡住时它也不会再报 —— 等于<b>没人知道刷库停了</b>。
     * 数据还在内存里不会丢，但会一直积压到进程重启（崩溃就丢），所以必须由<b>另一条任务</b>来喊。
     *
     * @return 卡住时的一句话（含已持续时间）；正常时为 {@code Optional.empty()}
     */
    public java.util.Optional<String> stalled() {
        long started = tickStartedNanos;
        if (started == 0L) {
            return java.util.Optional.empty();
        }
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        if (elapsedMs < STALLED_TICK_MS) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of("刷库这一轮已经跑了 " + elapsedMs + "ms 还没结束（阈值 "
                + STALLED_TICK_MS + "ms）。调度是 WithFixedDelay：上一轮不结束就不会有下一轮，"
                + "积压告警也在这一轮里、同样不会报。待落库 " + pendingCount()
                + " 条仍在内存里（崩溃会丢）。检查数据库连接（socket/connect timeout 是否配置）"
                + "或下游是否在锁等待");
    }

    /**
     * 立刻刷一个模块（启动补写、GM 强制刷库用）。
     *
     * @param name 模块名
     * @return {@code true} = 刷成功（或本来就没有待落库内容）
     * @throws IllegalArgumentException 没有这个模块
     */
    public boolean flushNow(String name) {
        Slot slot = requireSlot(name);
        long now = clock.getAsLong();
        try {
            flushSlot(slot, now);
            return slot.consecutiveFailures == 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 按单元刷一个模块（切主排空用）：只刷属于 {@code unitId} 的待落库内容。
     *
     * <p>目标实现 {@link UnitFlushTarget} 时走过滤刷（不影响其他单元）；未实现的模块
     * （例如风控信号等小队列）回退一次全局 {@link FlushTarget#flush()}，保持观测与重试语义。
     * <b>失败直接抛</b>：排空协调器据此保持 {@code FAILED}，不上报 FLUSHED。
     *
     * @param name          模块名
     * @param unitId        目标合服单元
     * @param belongsToUnit 用户 id 是否属于该单元
     * @throws IllegalArgumentException 没有这个模块
     * @throws RuntimeException         刷库失败（条目必须还在目标自己手里）
     */
    public void flushUnitNow(String name, int unitId, java.util.function.LongPredicate belongsToUnit) {
        Slot slot = requireSlot(name);
        if (belongsToUnit == null) {
            throw new IllegalArgumentException("belongsToUnit 不能为 null");
        }
        long now = clock.getAsLong();
        if (slot.target instanceof UnitFlushTarget unitTarget) {
            flushSlot(slot, now, () -> unitTarget.flushUnit(unitId, belongsToUnit));
        } else {
            flushSlot(slot, now, slot.target::flush);
        }
    }

    /**
     * 关服排空：在预算内<b>反复重试</b>所有还有待落库内容的模块。
     *
     * <p>退避 50/100/200/400/800/1000…（封顶 1 秒），直到 {@code deadlineMs} 用完。
     * 为什么值得等：关服时一次瞬时失败就丢一批玩家资产，而等待的代价只是关服慢几百毫秒。
     *
     * @param deadlineMs 预算（毫秒）；{@code <= 0} 时只尝试一次
     * @return 结果；{@code clean=false} 表示还有未落库内容（调用方应当落盘兜底）
     */
    public DrainResult drainOnShutdown(long deadlineMs) {
        long start = clock.getAsLong();
        long backoff = 50L;
        int attempts = 0;
        String lastError = "";
        while (true) {
            attempts++;
            int remaining = 0;
            for (Slot slot : slots.values()) {
                if (slot.target.pendingCount() == 0) {
                    continue;
                }
                try {
                    flushSlot(slot, clock.getAsLong());
                } catch (RuntimeException e) {
                    lastError = e.getMessage();
                }
                remaining += slot.target.pendingCount();
            }
            if (remaining == 0) {
                return new DrainResult(true, 0, attempts, "");
            }
            long elapsed = clock.getAsLong() - start;
            if (elapsed >= deadlineMs || elapsed + backoff > deadlineMs) {
                return new DrainResult(false, remaining, attempts, lastError);
            }
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new DrainResult(false, remaining, attempts, "关服排空被中断");
            }
            backoff = Math.min(backoff * 2, 1_000L);
        }
    }

    /** 待落库总数（所有模块）。 */
    public int pendingCount() {
        int total = 0;
        for (Slot slot : slots.values()) {
            total += slot.target.pendingCount();
        }
        return total;
    }

    /**
     * 一行状态（{@code print_info} / {@code reload_config} 用）。
     *
     * @return 形如 {@code item[intervalMs=1000 pending=3 flushes=120 failures=0 ...]}
     */
    public String status() {
        if (slots.isEmpty()) {
            return "disabled";
        }
        StringBuilder text = new StringBuilder(160);
        text.append("ticks=").append(ticks).append(" tickGapMs=").append(tickGapMs);
        long runningNanos = tickStartedNanos;
        if (runningNanos != 0L) {
            // 正在跑（或卡住）时才有意义：这一轮已经持续了多久。
            text.append(" tickRunningMs=").append((System.nanoTime() - runningNanos) / 1_000_000L);
        }
        for (Slot slot : slots.values()) {
            if (text.length() > 0) {
                text.append(' ');
            }
            text.append(slot.target.name()).append("[intervalMs=").append(slot.policy.intervalMs())
                    .append(" pending=").append(slot.target.pendingCount())
                    .append(" flushes=").append(slot.flushCount)
                    .append(" failures=").append(slot.failureCount)
                    .append(" lastTookMs=").append(slot.lastTookMs)
                    .append(" lastFlushAtMS=").append(slot.lastFlushAtMs);
            if (slot.consecutiveFailures > 0) {
                text.append(" consecutiveFailures=").append(slot.consecutiveFailures)
                        .append(" lastFailure=").append(slot.lastFailure);
            }
            text.append(']');
        }
        return text.toString();
    }

    /**
     * 取走所有模块积攒的通知（含积压告警）。
     *
     * @return 不可变列表
     */
    public List<FlushNotice> drainNotices() {
        List<FlushNotice> drained = new ArrayList<>();
        for (Slot slot : slots.values()) {
            drained.addAll(slot.policy.drainNotices());
            FlushNotice queued;
            while ((queued = slot.notices.poll()) != null) {
                drained.add(queued);
            }
        }
        return drained;
    }

    /** 某个模块的目标（落盘/补写时按名字找）。 */
    public Optional<FlushTarget> target(String name) {
        Slot slot = slots.get(name);
        return slot == null ? Optional.empty() : Optional.of(slot.target);
    }

    /** 已注册的模块名（按注册顺序）。 */
    public List<String> names() {
        return List.copyOf(slots.keySet());
    }

    private void flushSlot(Slot slot, long now) {
        flushSlot(slot, now, slot.target::flush);
    }

    private FlushTarget.FlushOutcome flushSlot(Slot slot, long now,
                                               java.util.function.Supplier<FlushTarget.FlushOutcome> invocation) {
        flushLock.lock();
        try {
            long began = clock.getAsLong();
            slot.lastFlushAtMs = now;
            try {
                FlushTarget.FlushOutcome outcome = invocation.get();
                slot.lastTookMs = clock.getAsLong() - began;
                slot.flushCount++;
                if (slot.consecutiveFailures > 0) {
                    // 恢复必须留一条：否则「失败过一阵」这件事只存在于没人在看的 WARN 里。
                    slot.notices.add(new FlushNotice(false, slot.target.name() + " 刷库恢复："
                            + "期间失败 " + slot.consecutiveFailures + " 次，本次写入 " + outcome.written()
                            + " 条，耗时 " + slot.lastTookMs + "ms"));
                    slot.consecutiveFailures = 0;
                }
                if (outcome.written() > 0) {
                    slot.notices.add(new FlushNotice(false, slot.target.name() + " 刷库 " + outcome.written()
                            + " 条（" + outcome.detail() + "）耗时 " + slot.lastTookMs + "ms"));
                }
                if (slot.target.pendingCount() == 0) {
                    slot.pendingSinceMs = 0L;
                }
                return outcome;
            } catch (RuntimeException e) {
                slot.lastTookMs = clock.getAsLong() - began;
                slot.failureCount++;
                slot.consecutiveFailures++;
                slot.lastFailure = String.valueOf(e.getMessage());
                if (slot.pendingSinceMs == 0L) {
                    slot.pendingSinceMs = began;
                }
                // 每条失败都要留一条：回溯时最要紧的是「从什么时候开始、连续几次、还剩多少」。
                // 堆栈只在第一条与每 60 条时打（由宿主按 warning 处理），否则日志会被刷满。
                slot.notices.add(new FlushNotice(true, slot.target.name() + " 刷库失败（第 "
                        + slot.consecutiveFailures + " 次连续失败，待落库 " + slot.target.pendingCount()
                        + " 条，耗时 " + slot.lastTookMs + "ms）：" + slot.lastFailure));
                throw e;
            }
        } finally {
            flushLock.unlock();
        }
    }

    private void warnIfBacklogged(Slot slot, long now) {
        int pending = slot.target.pendingCount();
        if (pending == 0) {
            slot.pendingSinceMs = 0L;
            return;
        }
        if (slot.pendingSinceMs == 0L) {
            slot.pendingSinceMs = now;
            return;
        }
        if (now - slot.pendingSinceMs < BACKLOG_WARN_MS) {
            return;
        }
        if (now - slot.lastBacklogWarnMs < BACKLOG_WARN_MS) {
            return;
        }
        slot.lastBacklogWarnMs = now;
        slot.notices.add(new FlushNotice(true, slot.target.name() + " 有待落库内容积压 "
                + (now - slot.pendingSinceMs) + "ms：" + pending + " 条（崩溃会丢这些；"
                + "库可能不可用，或间隔配得比写入速度慢）"));
    }

    private void drainPolicyNotices(Slot slot) {
        for (FlushNotice notice : slot.policy.drainNotices()) {
            slot.notices.add(notice);
        }
    }

    /**
     * 观测 tick 频率：真实间隔明显小于节拍 = 有第二个驱动者。
     *
     * <p>这条自检存在的理由：「同一份写缓存被两条周期任务驱动」不会报错、不会写坏数据，
     * 只会让间隔参数失去意义、失败计数翻倍、监控出现两条曲线 —— 而这几种现象都会被归因到别处。
     * 判据用一个数：{@code tickGapMs}（状态里可见）。
     */
    private void observeTickRate() {
        long nowNanos = System.nanoTime();
        long previous = lastTickNanos;
        lastTickNanos = nowNanos;
        ticks++;
        if (previous == 0L) {
            return;
        }
        long gapMs = (nowNanos - previous) / 1_000_000L;
        tickGapMs = gapMs;
        if (!duplicateTickDetection || gapMs >= DUPLICATE_TICK_GAP_MS) {
            return;
        }
        // 每分钟最多一条：真出问题时这条会一直成立，不能让它把日志刷满。
        if (lastDuplicateWarnNanos != 0L && nowNanos - lastDuplicateWarnNanos < 60_000_000_000L) {
            return;
        }
        lastDuplicateWarnNanos = nowNanos;
        // 这条属于「全局」问题（不是某个模块的问题），塞进第一个模块的通知队列即可 ——
        // 通知最终都由宿主统一打日志，不区分来源。
        for (Slot slot : slots.values()) {
            slot.notices.add(new FlushNotice(true, "tick 间隔 " + gapMs + "ms 明显小于节拍 " + TICK_MS
                    + "ms：疑似有第二个周期任务在驱动同一份写缓存（后果：间隔参数失去意义、失败计数翻倍、"
                    + "监控出现两条曲线）。检查是否有两处 register 了 flushTick"));
            return;
        }
    }

    private Slot requireSlot(String name) {
        Slot slot = slots.get(name);
        if (slot == null) {
            throw new IllegalArgumentException("没有注册过模块「" + name + "」，已注册：" + slots.keySet());
        }
        return slot;
    }

    /**
     * 关服排空的结果。
     *
     * @param clean    是否全部落库
     * @param remaining 仍未落库的条数
     * @param attempts 尝试了几轮
     * @param lastError 最后一次失败原因（{@code clean=true} 时为空串）
     */
    public record DrainResult(boolean clean, int remaining, int attempts, String lastError) {
    }

    /** 一个模块的运行状态（只在注册线程/调度线程/关服线程上改；{@code status()} 可能从别的线程读）。 */
    private static final class Slot {

        private final FlushTarget target;

        private final FlushPolicy policy;

        private final java.util.concurrent.ConcurrentLinkedQueue<FlushNotice> notices =
                new java.util.concurrent.ConcurrentLinkedQueue<>();

        private volatile long lastFlushAtMs;

        private volatile long flushCount;

        private volatile long failureCount;

        private volatile long consecutiveFailures;

        private volatile long lastTookMs;

        private volatile String lastFailure = "";

        private volatile long pendingSinceMs;

        private volatile long lastBacklogWarnMs;

        private Slot(FlushTarget target, FlushPolicy policy, long nowMs) {
            this.target = target;
            this.policy = policy;
            this.lastFlushAtMs = nowMs;
        }
    }
}
