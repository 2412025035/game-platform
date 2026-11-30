package com.zyd.game.rpc.warzone.consumer;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.misc.warzone.WarZoneNotPublishedException;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.sync.Readiness;
import com.zyd.game.misc.warzone.sync.SyncReport;
import com.zyd.game.misc.warzone.sync.WarZoneNodeCache;
import com.zyd.game.misc.warzone.sync.WarZoneSync;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;

/**
 * <b>游戏服角色的组合根</b>：把「查询客户端 + 本地缓存 + 刷新驱动器 + 刷新节拍」装配起来。
 *
 * <p><b>它解决的问题</b>：游戏服查「某个服属于哪个战区」时<b>不能每次都走 RPC</b> ——
 * 一次活动里同一批玩家会反复问同一个问题，而且两次查询之间若正好发生发布，
 * 同一次活动就会拿到两个版本，而活动自己并不知道。所以这里的做法是：
 * <b>周期把「最新但可能还没生效」的版本拉进本地，业务只读本地那份</b>。
 *
 * <p><b>为什么拉 latest 而不是 snapshotAt(now)</b>：按时刻查只回答「那一刻生效的是谁」，
 * 未来才生效的版本查不到 —— 拿它做刷新，节点永远比发布晚一个周期（任务书 §8.5）。
 *
 * <p><b>但只拉 latest 也不够</b>：latest 可能还没生效（提前量窗口），此时本地只有一份未来版本，
 * 业务问「现在」会得到 NOT_PUBLISHED —— 一个<b>在窗口期内重启</b>的节点就答不出「现在」。
 * 所以 {@link #refresh()} 在拉完 latest 之后，若此刻仍没有覆盖版本，会补拉「此刻生效的那一份」
 * （见 {@link #EVENT_BACKFILL}）。稳态下不产生额外 RPC。
 *
 * <p><b>为什么要暴露 {@link #readiness}</b>：缓存不只回答「有没有」，还回答「为什么没有」
 * （从没加载 / 缺这个版本 / 摘要不符 / 传输失败）。只给业务一个布尔值，
 * 表现会是「活动起不来，但没人知道为什么」。
 *
 * <p><b>刷新任务自己吞异常</b>：{@code ScheduledExecutorService} 的任务一旦抛异常，
 * <b>后续执行会被静默取消</b> —— 没有日志、没有异常，只是「角色还在跑，但再也没刷新过」。
 * {@link WarZoneSync#pull} 已经把传输故障折成 {@link SyncReport.Outcome#FAILED}，
 * 这里再兜一层，防的是日志出口与缓存本身抛。
 *
 * <p><b>生命周期</b>：{@link #start()} 幂等 —— 「只起一个刷新线程」由它保证，
 * 但<b>每次调用都会同步拉一轮</b>（重复调用等于「顺手再刷一次」，不是「什么都不做」，
 * 因为返回一个假的成功报告比多刷一次更危险）。{@link #close()} 可重复调用。
 * <b>本类不关 {@link WarZoneQueryClient}</b>：客户端由调用方创建、由调用方关 ——
 * 同一进程里跨服 / GM 角色可能共用同一个客户端。
 *
 * <p><b>并发</b>：缓存本身线程安全（内部 {@code ReentrantLock}）；{@link #refresh()} 可被业务线程
 * 与刷新线程同时调用，最多多花一次网络往返。
 */
public final class WarZoneGameServerRole implements AutoCloseable {

    /** 每轮刷新都发：刷新节拍与就绪曲线。 */
    public static final String EVENT_REFRESH = "warzone.game.refresh";

    /** 一轮刷新失败时发（角色继续刷新，不会停摆）。 */
    public static final String EVENT_REFRESH_FAILED = "warzone.game.refresh.failed";

    /**
     * 在「预加载窗口」里补拉了此刻生效的那一份时发。
     *
     * <p>见 {@link #refresh()} 里的说明：只拉 latest 会让<b>重启后落在窗口内</b>的节点答不出「现在」。
     */
    public static final String EVENT_BACKFILL = "warzone.game.backfill";

    public static final String EVENT_STARTED = "warzone.game.started";

    public static final String EVENT_STOPPED = "warzone.game.stopped";

    /**
     * 运行参数。
     *
     * @param purpose           用途（一个角色负责一个用途；多个用途起多个角色，缓存互不干扰）
     * @param refreshIntervalMs 刷新间隔；必须为正 —— 不提供「只在启动时拉一次」，
     *                          那会让节点在版本切换后一直用旧版本且不报错
     */
    public record Config(String purpose, long refreshIntervalMs) {

        public Config {
            Objects.requireNonNull(purpose, "purpose");
            if (purpose.isBlank()) {
                throw new IllegalArgumentException("purpose 不能为空");
            }
            if (refreshIntervalMs <= 0) {
                throw new IllegalArgumentException("refreshIntervalMs 必须为正：" + refreshIntervalMs);
            }
        }
    }

    private static final long CLOSE_TIMEOUT_SECONDS = 5L;

    private final Config config;
    private final WarZoneQueryClient client;
    private final LogSink logSink;
    private final LongSupplier clockMs;

    private final WarZoneNodeCache cache = new WarZoneNodeCache();
    private final WarZoneSync sync;

    private final AtomicLong refreshCount = new AtomicLong();
    private final AtomicLong failedRefreshCount = new AtomicLong();

    /** 互斥 {@link #start()} 与 {@link #close()}，避免重复建调度器或关服竞态。 */
    private final ReentrantLock lifecycleLock = new ReentrantLock();

    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> task;
    private boolean started;

    public WarZoneGameServerRole(WarZoneQueryClient client, Config config, LogSink logSink) {
        this(client, config, logSink, System::currentTimeMillis);
    }

    /**
     * @param clockMs 时钟（用例注入假时钟；<b>只影响报告里的就绪判定</b>，不影响拉什么版本）
     */
    public WarZoneGameServerRole(WarZoneQueryClient client, Config config, LogSink logSink,
                                 LongSupplier clockMs) {
        Objects.requireNonNull(client, "client");
        this.client = client;
        this.config = Objects.requireNonNull(config, "config");
        this.logSink = Objects.requireNonNull(logSink, "logSink");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.sync = new WarZoneSync(client.asSource(), cache);
    }

    /**
     * 启动：<b>先同步拉一轮</b>（返回值就是「现在能不能服务」），再起周期刷新。
     *
     * @return 本次同步刷新的结果；{@code outcome=FAILED} 不会抛 —— 网络暂时不通时角色仍然要起来，
     *         下一轮会重试。要区分「起不来」与「还没拉到」，看 {@link SyncReport#failed()}
     */
    public SyncReport start() {
        lifecycleLock.lock();
        try {
            if (started) {
                return refresh();
            }
            started = true;
            scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "warzone-game-refresh");
                thread.setDaemon(true);
                return thread;
            });
            SyncReport first = refresh();
            task = scheduler.scheduleWithFixedDelay(this::runOnce, config.refreshIntervalMs(),
                    config.refreshIntervalMs(), TimeUnit.MILLISECONDS);
            logSink.log(LogLevel.INFO, EVENT_STARTED, Logs.fields(
                    "purpose", config.purpose(),
                    "refreshIntervalMs", config.refreshIntervalMs(),
                    "loadedVersion", loadedVersion()));
            return first;
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * 手动刷新一轮（活动开始前的显式预热、运维命令用；与周期刷新共用同一条路径）。
     *
     * <p><b>为什么只拉 latest 还不够</b>（2026-11-04 由用例逼出来）：{@code latest} 只给「最新那一版」，
     * 而它可能<b>还没生效</b>（提前量窗口）。此时本地只有一份未来版本，
     * 业务问「现在这个服属于哪个战区」会得到 NOT_PUBLISHED ——
     * 一个<b>在窗口期内重启</b>的游戏服就会答不出「现在」，表现为活动起不来而没人知道原因。
     * 所以拉完 latest 之后，若此刻还没有可用的覆盖版本，就补拉「此刻生效的那一份」；
     * 缓存会在下一版到达时把它的开放终点接到新版起点上（{@code WarZoneNodeCache} 的衔接规则）。
     *
     * <p>这一次补拉<b>只在窗口期内发生</b>（正常运行时最新那份本来就覆盖「现在」），
     * 所以稳态下每轮仍然只有一次 RPC。
     */
    public SyncReport refresh() {
        long now = clockMs.getAsLong();
        SyncReport report = sync.pull(config.purpose(), now);
        if (report.failed()) {
            failedRefreshCount.incrementAndGet();
            logSink.log(LogLevel.WARN, EVENT_REFRESH_FAILED, Logs.fields(
                    "purpose", config.purpose(),
                    "atMs", now,
                    "reason", report.failure()));
            return report;
        }
        ensureAnswerableNow(now);
        refreshCount.incrementAndGet();
        logSink.log(LogLevel.INFO, EVENT_REFRESH, Logs.fields(
                "purpose", config.purpose(),
                "atMs", now,
                "outcome", report.outcome(),
                "fetchedVersion", report.fetchedVersion(),
                "ready", cache.readiness(config.purpose(), now).ready(),
                "readyStatus", cache.readiness(config.purpose(), now).status()));
        return new SyncReport(report.purpose(), report.atMs(), report.outcome(), report.fetchedVersion(),
                cache.readiness(config.purpose(), now), report.failure());
    }

    /**
     * {@code atMs} 时刻生效的快照（只读本地，不做任何 I/O）。
     *
     * @throws WarZoneNotPublishedException 本地没有覆盖该时刻的版本；
     *         要原因用 {@link #readiness}（它会把「为什么没有」写清楚）
     */
    public WarZoneSnapshot snapshotAt(long atMs) {
        return cache.snapshotFor(config.purpose(), atMs);
    }

    /**
     * 某个服在 {@code atMs} 的战区归属。
     *
     * @return 战区身份；该服被排除时返回 {@code null}（合法结果）
     * @throws WarZoneNotPublishedException 本地没有覆盖该时刻的版本（要拦住活动，不能当成「空战区」）
     */
    public WarZoneRef warZoneOf(long atMs, int zoneId) {
        return snapshotAt(atMs).warZoneOf(zoneId);
    }

    /** 就绪判定：能回答 / 不能回答 + 为什么。业务侧起活动前应先问这一句。 */
    public Readiness readiness(long atMs) {
        return cache.readiness(config.purpose(), atMs);
    }

    /** 本地已加载的最大版本号；一份都没有返回 0（调用方据此判断「还没准备好」）。 */
    public long loadedVersion() {
        return cache.latest(config.purpose()).map(WarZoneSnapshot::snapshotVersion).orElse(0L);
    }

    /** 本地已加载的版本（升序）。诊断用；不要拿它做业务判断。 */
    public List<WarZoneSnapshot> loaded() {
        return cache.loaded(config.purpose());
    }

    /** 最近被拒绝 / 冲突的记录（最多 8 条，新的在后）。供监控与排查使用。 */
    public List<String> problems() {
        return cache.problems(config.purpose());
    }

    public long refreshCount() {
        return refreshCount.get();
    }

    public long failedRefreshCount() {
        return failedRefreshCount.get();
    }

    /** 缓存本体（运维核对 / 用例断言用；业务代码请走上面几个方法）。 */
    public WarZoneNodeCache cache() {
        return cache;
    }

    @Override
    public void close() {
        lifecycleLock.lock();
        try {
            if (task != null) {
                task.cancel(false);
                task = null;
            }
            if (scheduler != null) {
                scheduler.shutdown();
                try {
                    if (!scheduler.awaitTermination(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        scheduler.shutdownNow();
                    }
                } catch (InterruptedException e) {
                    scheduler.shutdownNow();
                    Thread.currentThread().interrupt();
                }
                scheduler = null;
            }
            if (started) {
                started = false;
                logSink.log(LogLevel.INFO, EVENT_STOPPED, Logs.fields(
                        "purpose", config.purpose(),
                        "refreshCount", refreshCount.get(),
                        "failedRefreshCount", failedRefreshCount.get(),
                        "loadedVersion", loadedVersion()));
            }
        } finally {
            lifecycleLock.unlock();
        }
    }

    /**
     * 保证「此刻」能回答：本地没有覆盖 {@code now} 的版本时，补拉此刻生效的那一份。
     *
     * <p>只在预加载窗口里才会真的发请求 —— 稳态下最新那份本来就覆盖「现在」，直接返回。
     * 传输故障在这里<b>不抛</b>：本轮已经按 {@code FAILED} 处理过了（调用点在 pull 成功之后），
     * 补拉失败只意味着「这一轮仍然答不出现在」，下一轮会再试。
     */
    private void ensureAnswerableNow(long now) {
        if (cache.readiness(config.purpose(), now).ready()) {
            return;
        }
        WarZoneQueryClient.SnapshotReply reply;
        try {
            reply = client.snapshotAt(config.purpose(), now);
        } catch (RuntimeException e) {
            failedRefreshCount.incrementAndGet();
            logSink.log(LogLevel.WARN, EVENT_REFRESH_FAILED, Logs.fields(
                    "purpose", config.purpose(),
                    "atMs", now,
                    "reason", "补拉此刻生效版本失败：" + e.getClass().getSimpleName() + " - " + e.getMessage()));
            return;
        }
        if (!reply.ok() || reply.snapshot() == null) {
            return;
        }
        if (cache.apply(reply.snapshot())) {
            logSink.log(LogLevel.INFO, EVENT_BACKFILL, Logs.fields(
                    "purpose", config.purpose(),
                    "atMs", now,
                    "backfilledVersion", reply.snapshot().snapshotVersion(),
                    "latestVersion", loadedVersion()));
        }
    }

    /** 周期刷新的入口：这里必须自己吞异常，否则调度会被静默取消（见类注释）。 */
    private void runOnce() {
        try {
            refresh();
        } catch (RuntimeException e) {
            failedRefreshCount.incrementAndGet();
            logSink.log(LogLevel.ERROR, EVENT_REFRESH_FAILED, Logs.fields(
                    "purpose", config.purpose(),
                    "error", e.getClass().getSimpleName(),
                    "message", e.getMessage()));
        }
    }
}
