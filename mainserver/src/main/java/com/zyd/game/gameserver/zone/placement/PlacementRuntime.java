package com.zyd.game.gameserver.zone.placement;

import com.zyd.game.gameserver.log.MainLogger;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * <b>归属快照的进程级持有者</b>：定期加载、整份替换、保留上一份、给出观测读数。
 *
 * <p><b>当前阶段的边界</b>：只读。它不会推进任何状态、不会停写、不会刷库；状态迁移是后续阶段的事。
 * 这样做的目的是先把「归属从哪来、现在是谁、多久没刷新、路由用了哪条」变成可见事实，
 * 再谈切换。
 *
 * <p><b>加载失败保留上一份</b>：控制面短暂不可用不等于「所有单元无主」。把失败折成空快照，
 * 会让路由瞬间全部 {@code NO_ROUTE}，症状是「GM 踢人全报不在线」，而真正原因是查询失败。
 * 所以失败只计数 + 告警，读方继续用上一份。
 *
 * <p><b>为什么刷新线程是 daemon 且单线程</b>：P1b 的来源是资源库的一条小查询（几十行），
 * 单线程足够；daemon 保证它不会阻止进程退出。若将来查询变慢，再评估拆成独立线程，
 * 而不是现在猜。
 *
 * <p><b>并发</b>：{@code snapshot} 是 {@code volatile}，刷新线程写、业务线程读；
 * 读路径无锁。{@link PlacementStats} 自带并发计数。
 */
public final class PlacementRuntime {

    /**
     * 状态日志的最小间隔：刷新再快也不该每轮打一条。
     */
    private static final long MIN_STATUS_INTERVAL_MS = 30_000L;
    /**
     * 快照年龄超过刷新间隔的这么多倍就视为「刷新停了」，状态日志升级到 WARN。
     */
    private static final long STALE_AGE_MULTIPLIER = 3L;
    private static volatile PlacementRuntime current;
    private final PlacementSource source;
    private final long refreshIntervalMs;
    private final int localNodeId;
    private final LongSupplier clockMs;
    private final StatusSink statusSink;
    private final PlacementStats stats = new PlacementStats();
    private ScheduledExecutorService scheduler;
    private volatile PlacementSnapshot snapshot;
    private volatile String lastError = "";
    private volatile boolean started;

    /**
     * 已本地自裁的单元：{@code unitId → 自裁时的归属面板（owner, epoch）}。
     *
     * <p><b>为什么写闸不能只信快照</b>：控制面把单元切给新主（epoch+1、ACTIVE）之后，
     * 本进程的快照最长还有一轮刷新间隔（2 秒）是旧的 —— 那时它仍显示「ACTIVE 且 owner=自己」，
     * 写闸与登录闸都会放行，正是移交要堵的双写窗口（§3.2.4 ④ 第 4 步）。
     * 排空协调器在交接完成后立刻把单元记在这里，判定先问它。
     *
     * <p><b>何时解除</b>：只有快照给出了<b>同一个 owner 的更高代次</b>（说明控制面确实又把它交回本机），
     * 或者快照里该单元的 owner 已不是本机（旧记录自然失去意义）。「状态回 ACTIVE」本身不算解除：
     * 旧快照在切主前后也是 ACTIVE。
     */
    private final ConcurrentHashMap<Integer, Fenced> localFences = new ConcurrentHashMap<>();
    private ScheduledFuture<?> refreshFuture;
    private ScheduledFuture<?> statusFuture;

    /**
     * @param source            快照来源（不能为 {@code null}）
     * @param refreshIntervalMs 刷新间隔（必须为正）
     * @param localNodeId       本进程节点 id；{@code <= 0} = 未知（观测里原样打印）
     * @param clockMs           时钟（用例注入）
     * @param statusSink        状态日志出口（不能为 {@code null}；用例可传一个收集器，见
     *                          {@link #PlacementRuntime(PlacementSource, long, int, LongSupplier, Consumer)}）
     */
    public PlacementRuntime(PlacementSource source, long refreshIntervalMs, int localNodeId,
                            LongSupplier clockMs, StatusSink statusSink) {
        this.source = Objects.requireNonNull(source, "source");
        if (refreshIntervalMs <= 0) {
            throw new IllegalArgumentException("refreshIntervalMs 必须为正：" + refreshIntervalMs);
        }
        this.refreshIntervalMs = refreshIntervalMs;
        this.localNodeId = localNodeId;
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.statusSink = Objects.requireNonNull(statusSink, "statusSink");
        this.snapshot = PlacementSnapshot.empty(source.name(), 0L);
    }

    /**
     * 只关心「有输出」的出口（用例用）：丢弃异常标记，与历史签名兼容。
     */
    public PlacementRuntime(PlacementSource source, long refreshIntervalMs, int localNodeId,
                            LongSupplier clockMs, Consumer<String> statusSink) {
        this(source, refreshIntervalMs, localNodeId, clockMs, (line, abnormal) -> statusSink.accept(line));
    }

    /**
     * 生产构造：时钟用系统时间，状态日志走 {@code MainLogger.monitorLog}。
     *
     * <p><b>为什么不是 {@code defaultLog}</b>：周期指标与业务事件（登录、建号、踢人、SQL）
     * 必须分通道，否则指标每轮十几行会把真正要看的业务行淹掉；排障时也能只调
     * {@code com.zyd.game.gameserver.log.monitor} 一个日志器。
     *
     * <p><b>为什么健康时是 INFO、异常才 WARN</b>：健康那行（{@code placement.abnormal=0}）是
     * 「这一刻确实扫过」的证据，藏到 DEBUG 就等于「没异常」与「没跑」无法区分；
     * 它不吵，是因为落在 {@code .monitor} 通道、且是单行一条 —— 生产用日志配置把它
     * 单独接到指标文件即可，不必压级别。
     */
    public static PlacementRuntime production(PlacementSource source, long refreshIntervalMs, int localNodeId) {
        return new PlacementRuntime(source, refreshIntervalMs, localNodeId,
                System::currentTimeMillis, (line, abnormal) -> {
            if (abnormal) {
                MainLogger.monitorLog.warn(line);
            } else {
                MainLogger.monitorLog.info(line);
            }
        });
    }

    /**
     * 安装为进程级单例。
     *
     * @throws IllegalStateException 已经装过（说明有人绕过了启动/关闭生命周期）
     */
    public static void install(PlacementRuntime runtime) {
        Objects.requireNonNull(runtime, "runtime");
        if (current != null) {
            throw new IllegalStateException("<PlacementRuntime> 已经安装过："
                    + "归属快照是进程级单例，重复安装说明有人绕过了 PlacementExtension 的生命周期");
        }
        current = runtime;
    }

    /**
     * 当前实例；启动完成前为空。
     */
    public static Optional<PlacementRuntime> current() {
        return Optional.ofNullable(current);
    }

    /**
     * 拆除（幂等）。
     */
    public static void uninstall() {
        current = null;
    }

    private static void cancel(ScheduledFuture<?> future) {
        if (future != null) {
            future.cancel(false);
        }
    }

    /**
     * 启动：先同步加载一轮（失败也继续起），再按间隔刷新与打状态。
     */
    public void start() {
        if (started) {
            return;
        }
        started = true;
        if (scheduler == null) {
            scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "<placement-refresh>");
                thread.setDaemon(true);
                return thread;
            });
        }
        refresh();
        long statusIntervalMs = Math.max(MIN_STATUS_INTERVAL_MS, refreshIntervalMs * 2L);
        refreshFuture = scheduler.scheduleWithFixedDelay(this::refresh,
                refreshIntervalMs, refreshIntervalMs, TimeUnit.MILLISECONDS);
        statusFuture = scheduler.scheduleWithFixedDelay(this::logStatus,
                statusIntervalMs, statusIntervalMs, TimeUnit.MILLISECONDS);
    }

    /**
     * 停止（幂等）；停止后可以再次 {@link #start()}。
     */
    public void stop() {
        if (!started) {
            return;
        }
        started = false;
        cancel(refreshFuture);
        cancel(statusFuture);
        refreshFuture = null;
        statusFuture = null;
        ScheduledExecutorService currentScheduler = scheduler;
        scheduler = null;
        if (currentScheduler != null) {
            currentScheduler.shutdownNow();
        }
    }

    /**
     * 立即刷新一轮（管理命令/用例用）。
     */
    public void refreshNow() {
        refresh();
    }

    private void refresh() {
        try {
            PlacementSnapshot loaded = source.load();
            if (loaded == null) {
                throw new IllegalStateException("PlacementSource.load() 返回 null（source=" + source.name() + "）");
            }
            snapshot = loaded;
            resolveLocalFences(loaded);
            lastError = "";
            stats.markRefreshSuccess();
        } catch (RuntimeException t) {
            stats.markRefreshFailure();
            lastError = t.getClass().getSimpleName() + ": " + t.getMessage();
            // 失败要可见：控制面连不上与「真的无主」必须能分开。
            MainLogger.defaultLog.warn("<PlacementRuntime> 归属快照刷新失败，继续使用上一份：source={} error={}",
                    source.name(), lastError, t);
        }
    }

    /**
     * 交接完成后调用：立刻把该单元记为「本机不可再写/不可再登录」，不等下一轮快照刷新。
     *
     * <p><b>为什么必须在交接后立刻做</b>：控制面在收到 {@code FLUSHED} 后马上把 owner 切走并
     * epoch+1，而本进程的快照最长还有一轮（2 秒）是旧的。旧快照显示「ACTIVE 且 owner=自己」，
     * 写闸会放行 —— 那正是「两个进程同时认为我有这个用户」（§3.2.4 ④）。
     *
     * <p>重复调用是幂等的；只在同一 owner 上取更高代次。
     *
     * @param unitId     单元
     * @param ownerNodeId 自裁时快照里的 owner（通常就是本机）
     * @param ownerEpoch  自裁时的代次
     */
    public void fenceLocally(int unitId, int ownerNodeId, long ownerEpoch) {
        if (unitId <= 0) {
            throw new IllegalArgumentException("unitId 必须为正：" + unitId);
        }
        localFences.merge(Integer.valueOf(unitId), new Fenced(ownerNodeId, ownerEpoch),
                (existing, incoming) -> incoming.ownerEpoch() > existing.ownerEpoch() ? incoming : existing);
        MainLogger.defaultLog.info("<PlacementRuntime> 本地自裁 unit={} owner={} epoch={}："
                + "交接已发生，本机不再接该单元的新登录/新写（等控制面结论）",
                unitId, ownerNodeId, ownerEpoch);
    }

    /**
     * 某个单元是否已被本地自裁（交接之后、快照追上之前的那段时间）。
     *
     * <p>写闸与登录闸在对快照下结论<b>之前</b>先问这一个，命中就直接拒绝。
     */
    public boolean isLocallyFenced(int unitId) {
        return localFences.containsKey(Integer.valueOf(unitId));
    }

    /** 当前本地自裁的单元数（观测用）。 */
    public int locallyFencedCount() {
        return localFences.size();
    }

    /**
     * 按新快照解除已无意义的自裁：
     * <ul>
     *   <li>该单元 owner 已不是自裁时的 owner（归属已明确改变）→ 解除；</li>
     *   <li>owner 相同但代次更高（控制面确实又交回本机）→ 解除；</li>
     *   <li>owner 与代次都没变（旧快照，或切主还没落库）→ <b>保持</b>。</li>
     * </ul>
     */
    private void resolveLocalFences(PlacementSnapshot loaded) {
        for (Integer unitId : localFences.keySet()) {
            UnitPlacement placement = loaded.placementOf(unitId.intValue()).orElse(null);
            Fenced fence = localFences.get(unitId);
            if (fence == null) {
                continue;
            }
            boolean release = placement == null
                    || placement.ownerNodeId() != fence.ownerNodeId()
                    || placement.ownerEpoch() > fence.ownerEpoch();
            if (release) {
                localFences.remove(unitId);
                MainLogger.defaultLog.info("<PlacementRuntime> 解除本地自裁 unit={}：快照={}，自裁时={}",
                        unitId, placement == null ? "无记录" : describe(placement), describe(fence));
            }
        }
    }

    private static String describe(UnitPlacement placement) {
        return "owner=" + placement.ownerNodeId() + " epoch=" + placement.ownerEpoch()
                + " state=" + placement.state();
    }

    private static String describe(Fenced fence) {
        return "owner=" + fence.ownerNodeId() + " epoch=" + fence.ownerEpoch();
    }

    /** 本地自裁记录：自裁那一刻看到的归属面板。 */
    private record Fenced(int ownerNodeId, long ownerEpoch) {
    }

    private void logStatus() {
        try {
            long nowMs = clockMs.getAsLong();
            long ageMs = snapshotAgeMs();
            boolean abnormal = PlacementReport.abnormalUnitCount(snapshot) > 0
                    || !lastError.isEmpty()
                    || ageMs < 0L
                    || ageMs > refreshIntervalMs * STALE_AGE_MULTIPLIER;
            statusSink.log(PlacementReport.summary(snapshot, stats, localNodeId, nowMs, ageMs,
                    lastError, source.name()), abnormal);
        } catch (RuntimeException t) {
            // 状态日志只是观测，不能因为它失败而停掉刷新线程。
            MainLogger.defaultLog.warn("<PlacementRuntime> 状态日志输出失败（不影响刷新）", t);
        }
    }

    /**
     * 当前快照；永不返回 {@code null}（未加载时是空快照）。
     */
    public PlacementSnapshot snapshot() {
        return snapshot;
    }

    public PlacementStats stats() {
        return stats;
    }

    public int localNodeId() {
        return localNodeId;
    }

    public String sourceName() {
        return source.name();
    }

    public String lastError() {
        return lastError;
    }

    /**
     * 距上次成功刷新的毫秒数；{@code -1} = 还没成功加载过。
     */
    public long snapshotAgeMs() {
        PlacementSnapshot currentSnapshot = snapshot;
        if (currentSnapshot.loadedAtMs() <= 0) {
            return -1L;
        }
        return Math.max(0L, clockMs.getAsLong() - currentSnapshot.loadedAtMs());
    }

    /**
     * 本机是否是该单元在 ACTIVE 状态下的持有者。
     *
     * <p>P0 只给观测/后续登录闸使用；路由用的是「谁是 owner」而不是「是不是我」。
     */
    public boolean isOwner(int unitId) {
        if (isLocallyFenced(unitId)) {
            return false;
        }
        return snapshot.placementOf(unitId)
                .map(placement -> placement.isOwnedBy(localNodeId))
                .orElse(false);
    }

    /**
     * 把「状态 + 是不是本机」合成一个答案：登录闸与写闸都只认这一个结论。
     *
     * <p><b>没有记录 / 本机节点未知 → {@link PlacementDecision#UNKNOWN}</b>：P0 静态口径下
     * 这是常态，调用方按接入前的行为处理（放行）。把它当成拒绝会让没有归属快照的部署直接不可用。
     *
     * <p><b>与本地自裁的关系</b>：{@link #resolveLocalFences} 在新快照里<b>没有</b>该单元记录时也会
     * 解除自裁。这只在快照能完整表达归属时是安全的；若来源可能间歇性缺行，自裁会被过早解除，
     * 之后这里对缺行回 UNKNOWN，写闸/登录闸按上面的旧约定<b>放行</b>。因此缺行是否等于
     * 「归属已明确不是本机」由 {@code PlacementSource} 的完整性保证决定，不能只靠本类推断
     * （待验证，见 docs/history/plan-status.md 第三节）。
     */
    public PlacementDecision decisionOf(int unitId) {
        if (isLocallyFenced(unitId)) {
            // 交接已完成、快照还没追上：旧快照会显示「ACTIVE 且 owner=自己」，不能据此放行。
            return PlacementDecision.NOT_OWNER;
        }
        UnitPlacement placement = snapshot.placementOf(unitId).orElse(null);
        if (placement == null || localNodeId <= 0 || placement.state() == PlacementState.UNKNOWN) {
            return PlacementDecision.UNKNOWN;
        }
        if (placement.ownerNodeId() != localNodeId) {
            return PlacementDecision.NOT_OWNER;
        }
        switch (placement.state()) {
            case ACTIVE:
                return PlacementDecision.ALLOW;
            case DRAINING:
            case FLUSHED:
                return PlacementDecision.MIGRATING;
            case FENCED:
                return PlacementDecision.NOT_OWNER;
            case UNKNOWN:
            default:
                return PlacementDecision.UNKNOWN;
        }
    }

    /**
     * 可读报告；{@code onlineUsersOfUnit} 返回 {@code null}/负数时显示 {@code n/a}。
     */
    public String describe(Function<Integer, Integer> onlineUsersOfUnit) {
        return PlacementReport.describe(snapshot, stats, localNodeId, clockMs.getAsLong(),
                snapshotAgeMs(), lastError, onlineUsersOfUnit, source.name());
    }

    /**
     * 周期状态日志出口：{@code abnormal} 为 {@code true} 表示这一轮有值得告警的事实
     * （异常单元 / 刷新失败 / 快照过期），实现据此决定落到哪个通道、用什么级别。
     */
    @FunctionalInterface
    public interface StatusSink {

        void log(String line, boolean abnormal);
    }
}