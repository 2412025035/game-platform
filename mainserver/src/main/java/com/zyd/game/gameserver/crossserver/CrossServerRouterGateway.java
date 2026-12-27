package com.zyd.game.gameserver.crossserver;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.misc.node.NodeDirectoryConflict;
import com.zyd.game.misc.node.NodeRegistrations;
import com.zyd.game.misc.node.NodeRegistrySnapshot;
import com.zyd.game.misc.node.NodeRole;
import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.placement.CrossNodeInfo;
import com.zyd.game.misc.warzone.placement.GroupPlacement;
import com.zyd.game.misc.warzone.placement.NodeDirectory;
import com.zyd.game.misc.warzone.placement.PlacementNodeRegistrations;
import com.zyd.game.misc.warzone.placement.PlacementSnapshot;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;

/**
 * <b>游戏服侧的多路跨服网关</b>：按「用途 + 区服」在本地路由表里算出该打哪台跨服进程。
 *
 * <h2>路由怎么算（全在本地，热路径零控制面 RPC）</h2>
 * <pre>
 * (purpose, zoneId) → 战区快照里的 groupIndex → 承载方案里的 ownerNodeId + ownerEpoch
 *   → 节点目录里的 host:port（按 generation 复用通道）
 * </pre>
 * 三张表都由后台按 {@code refreshIntervalMs} 整体刷新；刷新失败<b>保留旧表</b> —— 控制面抖一下
 * 不应该让所有跨服活动当场停摆。
 *
 * <h2>为什么两套网关并存</h2>
 * {@link CrossServerGateway}（旧）是「一个用途、一个固定地址」；本类不写死地址，
 * 扩缩容与切主只改控制面，游戏服无需重启。新业务用本类，旧路径保持可用。
 *
 * <h2>收到 {@code NOT_OWNER} 怎么办</h2>
 * 只做两件事：把结果原样交回调用方 + <b>限频触发一次刷新</b>（默认 1 秒最多一次）。
 * <b>绝不自动重发原请求</b>：跨服操作可能不幂等（发奖、扣资源），自动重试会让一次超时变成两次副作用。
 *
 * <h2>并发</h2>
 * 路由表是一次性替换的不可变快照（{@code volatile}）；刷新由单线程调度执行。
 * 生命周期方法由调用方串行调用（组合根）。
 */
public final class CrossServerRouterGateway implements AutoCloseable {

    public static final String EVENT_DISABLED = "crossserver.router.disabled";

    public static final String EVENT_STARTED = "crossserver.router.started";

    public static final String EVENT_STOPPED = "crossserver.router.stopped";

    public static final String EVENT_REFRESH_FAILED = "crossserver.router.refresh_failed";

    public static final String EVENT_NOT_OWNER = "crossserver.router.not_owner";

    /** 静态 {@code nodeconfig} 与跨服节点目录里同一节点的地址对不上。 */
    public static final String EVENT_NODE_ADDRESS_CONFLICT = "crossserver.router.node_address_conflict";

    public static final String REASON_NO_ROUTE = "NO_ROUTE";

    public static final String REASON_NOT_READY = "NOT_READY";

    public static final String REASON_UNKNOWN_NODE = "UNKNOWN_NODE";

    /** 上下文键：调用方钉的版本（服务端会校验，不一致回 {@code VERSION_MISMATCH}）。 */
    public static final String CONTEXT_PURPOSE = "purpose";

    public static final String CONTEXT_SNAPSHOT_VERSION = "snapshot_version";

    public static final String CONTEXT_GROUP_INDEX = "group_index";

    public static final String CONTEXT_OWNER_EPOCH = "owner_epoch";

    public static final String CONTEXT_ZONE_ID = "zone_id";

    /** 收到 {@code NOT_OWNER} 后两次刷新之间的最小间隔：防一次批量失败把控制面打满。 */
    private static final long NOT_OWNER_REFRESH_MIN_INTERVAL_MS = 1_000L;

    /** 承载查询：某个战区版本下的承载方案 + 节点目录。 */
    public interface PlacementFeed {

        Optional<PlacementSnapshot> latest(String purpose, long snapshotVersion);

        NodeDirectory directory();
    }

    /** 战区查询：某个用途最新的战区快照（含 zone → group 的映射）。 */
    public interface WarZoneFeed {

        Optional<WarZoneSnapshot> latest(String purpose);
    }

    /** 一次跨服调用的传输口（实现按 node 的 {@code host:port} 复用通道）。 */
    public interface NodeCaller {

        PeerCallReply call(CrossNodeInfo node, String operation, Map<String, String> context, byte[] payload);
    }

    /** 解析出的路由意图（不含地址：地址在节点目录里，可能随时换代）。 */
    public record Route(String purpose, long snapshotVersion, int groupIndex, String ownerNodeId, long ownerEpoch) {

        public Route {
            Objects.requireNonNull(purpose, "purpose");
            Objects.requireNonNull(ownerNodeId, "ownerNodeId");
        }
    }

    private record PurposeRoutes(long snapshotVersion, Map<Integer, Integer> groupOfZone,
                                 Map<Integer, GroupPlacement> placementOfGroup) {

        private PurposeRoutes {
            groupOfZone = Map.copyOf(groupOfZone);
            placementOfGroup = Map.copyOf(placementOfGroup);
        }
    }

    private final CrossServerRouterGatewayConfig config;

    private final PlacementFeed placementFeed;

    private final WarZoneFeed warZoneFeed;

    private final NodeCaller nodeCaller;

    private final LogSink logSink;

    private final ScheduledExecutorService scheduler;

    /** 刷新协程执行器（虚拟线程）：调度线程只触发刷新任务，等待控制面 / JDBC 发生在虚拟线程上。 */
    private final ExecutorService refreshExecutor;

    /** 防重入：上一轮刷新未结束时跳过本轮触发。 */
    private final AtomicBoolean refreshInFlight = new AtomicBoolean();

    private final AtomicLong refreshCount = new AtomicLong();

    private final AtomicLong failedRefreshCount = new AtomicLong();

    private volatile Map<String, PurposeRoutes> routes = Map.of();

    private volatile NodeDirectory directory = NodeDirectory.empty();

    /** 静态节点目录（资源库 {@code nodeconfig}）；与运行期跨服目录比对地址用，空 = 不做检查。 */
    private volatile com.zyd.game.gameserver.zone.config.NodeDirectory staticNodes =
            com.zyd.game.gameserver.zone.config.NodeDirectory.empty();

    private volatile long lastNotOwnerRefreshAtMs = Long.MIN_VALUE / 2;

    /** 限频判定的互斥（禁用 {@code synchronized}：仓库全局约定）。 */
    private final java.util.concurrent.locks.ReentrantLock notOwnerLock = new java.util.concurrent.locks.ReentrantLock();

    private volatile boolean closed;

    public CrossServerRouterGateway(CrossServerRouterGatewayConfig config, PlacementFeed placementFeed,
                                    WarZoneFeed warZoneFeed, NodeCaller nodeCaller, LogSink logSink) {
        this(config, placementFeed, warZoneFeed, nodeCaller, logSink,
                com.zyd.game.gameserver.zone.config.NodeDirectory.empty());
    }

    /**
     * @param staticNodeDirectory 资源库 {@code nodeconfig} 的静态目录；用于与跨服节点目录比对地址
     *                            （传空目录表示不检查）
     */
    public CrossServerRouterGateway(CrossServerRouterGatewayConfig config, PlacementFeed placementFeed,
                                    WarZoneFeed warZoneFeed, NodeCaller nodeCaller, LogSink logSink,
                                    com.zyd.game.gameserver.zone.config.NodeDirectory staticNodeDirectory) {
        this.config = Objects.requireNonNull(config, "config");
        this.placementFeed = Objects.requireNonNull(placementFeed, "placementFeed");
        this.warZoneFeed = Objects.requireNonNull(warZoneFeed, "warZoneFeed");
        this.nodeCaller = Objects.requireNonNull(nodeCaller, "nodeCaller");
        this.logSink = Objects.requireNonNull(logSink, "logSink");
        this.staticNodes = staticNodeDirectory == null
                ? com.zyd.game.gameserver.zone.config.NodeDirectory.empty() : staticNodeDirectory;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "crossserver-router-refresh");
            thread.setDaemon(true);
            return thread;
        });
        this.refreshExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("crossserver-router-refresh-task-", 0).factory());
    }

    /** 按系统属性决定「建还是不建」；未配置只打一行 INFO，配置了但非法则抛。 */
    public static Optional<CrossServerRouterGateway> startIfConfigured(LogSink logSink) {
        Objects.requireNonNull(logSink, "logSink");
        Optional<CrossServerRouterGatewayConfig> config = CrossServerRouterGatewayConfig.loadConfigured();
        if (config.isEmpty()) {
            logSink.log(LogLevel.INFO, EVENT_DISABLED, Logs.fields(
                    "reason", "未设置 -D" + CrossServerRouterGatewayConfig.CONFIG_PATH_PROPERTY
                            + "，本进程不启用多路跨服网关"));
            return Optional.empty();
        }
        CrossServerRouterGatewayConfig cfg = config.get();
        PeerPlacementFeed placement = new PeerPlacementFeed(cfg.controlHost(), cfg.controlPort(), cfg.deadlineMs());
        PeerWarZoneFeed warZone = new PeerWarZoneFeed(cfg.controlHost(), cfg.controlPort(), cfg.deadlineMs());
        PeerNodeCaller caller = new PeerNodeCaller(cfg.deadlineMs());
        CrossServerRouterGateway gateway = new CrossServerRouterGateway(cfg, placement, warZone, caller, logSink,
                staticNodeDirectoryOrEmpty());
        gateway.start();
        return Optional.of(gateway);
    }

    /**
     * 读资源库 {@code nodeconfig} 的静态目录；区服还没加载时按「没有拓扑」处理。
     *
     * <p>降级方向是「跳过地址比对」，不会静默发网络请求，也不会挡网关启动 ——
     * 比对本身只是把「两份来源对不上」提前暴露，而不是路由的前置条件。
     */
    private static com.zyd.game.gameserver.zone.config.NodeDirectory staticNodeDirectoryOrEmpty() {
        try {
            com.zyd.game.gameserver.zone.config.NodeDirectory directory =
                    com.zyd.game.gameserver.zone.ZoneService.instance.getTopologySnapshot().nodeDirectory();
            return directory == null ? com.zyd.game.gameserver.zone.config.NodeDirectory.empty() : directory;
        } catch (RuntimeException e) {
            return com.zyd.game.gameserver.zone.config.NodeDirectory.empty();
        }
    }

    /** 热更 {@code nodeconfig} 后替换静态目录（下一次刷新生效）。 */
    public void staticNodeDirectory(com.zyd.game.gameserver.zone.config.NodeDirectory directory) {
        this.staticNodes = directory == null
                ? com.zyd.game.gameserver.zone.config.NodeDirectory.empty() : directory;
    }

    /** 拉一次路由表并启动周期刷新。 */
    public void start() {
        refresh();
        scheduler.scheduleWithFixedDelay(this::triggerRefresh, config.refreshIntervalMs(),
                config.refreshIntervalMs(), TimeUnit.MILLISECONDS);
        logSink.log(LogLevel.INFO, EVENT_STARTED, Logs.fields(
                "controlHost", config.controlHost(),
                "controlPort", config.controlPort(),
                "purposes", config.purposes(),
                "refreshIntervalMs", config.refreshIntervalMs()));
    }

    /** 调度线程只触发；刷新主体投到虚拟线程执行器，并防重入。 */
    private void triggerRefresh() {
        if (!refreshInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            refreshExecutor.execute(() -> {
                try {
                    refreshSafely();
                } finally {
                    refreshInFlight.set(false);
                }
            });
        } catch (RuntimeException e) {
            refreshInFlight.set(false);
        }
    }

    private void refreshSafely() {
        try {
            refresh();
        } catch (RuntimeException e) {
            // refresh() 内部已按用途捕获；这里兜底，防止调度线程死掉。
            logSink.log(LogLevel.ERROR, EVENT_REFRESH_FAILED, Logs.fields(
                    "error", e.getClass().getSimpleName() + " - " + e.getMessage()));
        }
    }

    /**
     * 整体刷新路由表。
     *
     * <p><b>逐用途失败只影响该用途</b>：保留它上一份可用的表 —— 控制面抖一下不该让所有跨服活动停摆。
     * 从没成功过的用途保持「无路由」（调用方拿到 {@code NOT_READY}），而不是一份猜出来的路由。
     */
    public void refresh() {
        Map<String, PurposeRoutes> next = new LinkedHashMap<>(routes);
        for (String purpose : config.purposes()) {
            try {
                Optional<WarZoneSnapshot> warZone = warZoneFeed.latest(purpose);
                if (warZone.isEmpty()) {
                    next.remove(purpose);
                    continue;
                }
                long snapshotVersion = warZone.get().snapshotVersion();
                Optional<PlacementSnapshot> placement = placementFeed.latest(purpose, snapshotVersion);
                if (placement.isEmpty()) {
                    next.remove(purpose);
                    continue;
                }
                next.put(purpose, build(warZone.get(), placement.get()));
            } catch (RuntimeException e) {
                failedRefreshCount.incrementAndGet();
                logSink.log(LogLevel.WARN, EVENT_REFRESH_FAILED, Logs.fields(
                        "purpose", purpose,
                        "error", e.getClass().getSimpleName() + " - " + e.getMessage(),
                        "action", "保留上一份可用路由表"));
            }
        }
        try {
            directory = placementFeed.directory();
            crossCheckNodeAddresses(directory);
        } catch (RuntimeException e) {
            failedRefreshCount.incrementAndGet();
            logSink.log(LogLevel.WARN, EVENT_REFRESH_FAILED, Logs.fields(
                    "scope", "nodeDirectory",
                    "error", e.getClass().getSimpleName() + " - " + e.getMessage(),
                    "action", "保留上一份节点目录"));
        }
        routes = Map.copyOf(next);
        refreshCount.incrementAndGet();
    }

    /**
     * 地址一致性检查：资源库 {@code nodeconfig}（静态）与跨服节点目录（运行期注册）必须对得上。
     *
     * <p><b>为什么是告警而不是启动失败</b>：这里是周期刷新线程，节点目录随时可能变化
     * （跨服进程滚动重启、换机器），把一次不一致变成停机等于「跨服抖动 = 游戏服重启」。
     * 不一致时记 ERROR 并带上两侧地址，让运维能直接定位是哪一行写错了；
     * 真正「绝不能带着错配置启动」的检查在跨服进程自己的 bootstrap 里。
     */
    private void crossCheckNodeAddresses(NodeDirectory runtimeDirectory) {
        com.zyd.game.gameserver.zone.config.NodeDirectory staticDirectory = staticNodes;
        if (staticDirectory == null || staticDirectory.size() == 0 || runtimeDirectory.nodes().isEmpty()) {
            return;
        }
        NodeRegistrySnapshot staticRegistry = new NodeRegistrySnapshot(staticDirectory.nodeIds().stream()
                .map(nodeId -> NodeRegistrations.ofHostPorts(Integer.toString(nodeId.intValue()),
                        Set.of(NodeRole.GAME), "default",
                        staticDirectory.tcpHostPortOf(nodeId.intValue()).orElse(""),
                        staticDirectory.peerHostPortOf(nodeId.intValue()).orElse(""), 0L))
                .toList());
        NodeRegistrySnapshot runtimeRegistry = new NodeRegistrySnapshot(runtimeDirectory.nodes().stream()
                .map(PlacementNodeRegistrations::of)
                .toList());
        for (NodeDirectoryConflict conflict : NodeRegistrySnapshot.crossCheck(staticRegistry, runtimeRegistry)) {
            logSink.log(LogLevel.ERROR, EVENT_NODE_ADDRESS_CONFLICT, Logs.fields(
                    "nodeId", conflict.nodeId(),
                    "field", conflict.field(),
                    "expected", conflict.expected(),
                    "actual", conflict.actual(),
                    "action", "核对 nodeconfig 与跨服节点注册是否有一侧没改；否则会出现「能查到节点但连不上」"));
        }
    }

    private static PurposeRoutes build(WarZoneSnapshot warZone, PlacementSnapshot placement) {
        Map<Integer, Integer> groupOfZone = new LinkedHashMap<>();
        for (WarZone zone : warZone.warZones()) {
            for (int zoneId : zone.zoneIds()) {
                groupOfZone.put(zoneId, zone.ref().groupIndex());
            }
        }
        Map<Integer, GroupPlacement> placementOfGroup = new LinkedHashMap<>();
        for (GroupPlacement group : placement.placements()) {
            placementOfGroup.put(group.groupIndex(), group);
        }
        return new PurposeRoutes(warZone.snapshotVersion(), groupOfZone, placementOfGroup);
    }

    /** 解析路由意图（不查地址）；诊断与用例用。 */
    public Optional<Route> route(String purpose, int zoneId) {
        PurposeRoutes purposeRoutes = routes.get(purpose);
        if (purposeRoutes == null) {
            return Optional.empty();
        }
        Integer groupIndex = purposeRoutes.groupOfZone().get(zoneId);
        if (groupIndex == null) {
            return Optional.empty();
        }
        GroupPlacement placement = purposeRoutes.placementOfGroup().get(groupIndex);
        if (placement == null) {
            return Optional.empty();
        }
        return Optional.of(new Route(purpose, purposeRoutes.snapshotVersion(), groupIndex,
                placement.ownerNodeId(), placement.ownerEpoch()));
    }

    /** 发一次跨服调用（不重试）。 */
    public PeerCallReply call(String purpose, int zoneId, String operation, byte[] payload) {
        return call(purpose, zoneId, operation, Map.of(), payload);
    }

    /**
     * 发一次跨服调用。
     *
     * @param extraContext 调用方附加的上下文（会与路由元信息合并；同名键以路由元信息为准）
     * @return 对端的结论；路由失败时返回 {@code REJECTED} + 机器可读原因
     */
    public PeerCallReply call(String purpose, int zoneId, String operation, Map<String, String> extraContext,
                              byte[] payload) {
        Objects.requireNonNull(purpose, "purpose");
        Objects.requireNonNull(operation, "operation");
        if (closed) {
            return rejected(REASON_NOT_READY, "网关已关闭");
        }
        Optional<Route> found = route(purpose, zoneId);
        if (found.isEmpty()) {
            boolean knownPurpose = routes.containsKey(purpose);
            return knownPurpose
                    ? rejected(REASON_NO_ROUTE, "用途 " + purpose + " 里 zoneId=" + zoneId
                            + " 没有归属（被排除或战区未覆盖）：不要重试，先确认目录与规则")
                    : rejected(REASON_NOT_READY, "用途 " + purpose + " 还没有可用的路由表"
                            + "（战区或承载方案未发布，或首次刷新尚未成功）");
        }
        Route route = found.get();
        CrossNodeInfo node = directory.node(route.ownerNodeId());
        if (node == null) {
            return rejected(REASON_UNKNOWN_NODE, "承载方案指向 nodeId=" + route.ownerNodeId()
                    + "，但节点目录里没有它（节点可能还没注册）");
        }
        Map<String, String> context = new LinkedHashMap<>();
        if (extraContext != null) {
            context.putAll(extraContext);
        }
        context.put(CONTEXT_PURPOSE, purpose);
        context.put(CONTEXT_SNAPSHOT_VERSION, Long.toString(route.snapshotVersion()));
        context.put(CONTEXT_GROUP_INDEX, Integer.toString(route.groupIndex()));
        context.put(CONTEXT_OWNER_EPOCH, Long.toString(route.ownerEpoch()));
        context.put(CONTEXT_ZONE_ID, Integer.toString(zoneId));

        PeerCallReply reply = nodeCaller.call(node, operation, context, payload);
        if (reply.status() == PeerStatus.REJECTED && "NOT_OWNER".equals(reply.reason())) {
            maybeRefreshOnNotOwner(route);
        }
        return reply;
    }

    private void maybeRefreshOnNotOwner(Route route) {
        long now = System.currentTimeMillis();
        notOwnerLock.lock();
        try {
            if (now - lastNotOwnerRefreshAtMs < NOT_OWNER_REFRESH_MIN_INTERVAL_MS) {
                return;
            }
            lastNotOwnerRefreshAtMs = now;
        } finally {
            notOwnerLock.unlock();
        }
        logSink.log(LogLevel.WARN, EVENT_NOT_OWNER, Logs.fields(
                "purpose", route.purpose(),
                "groupIndex", route.groupIndex(),
                "ownerNodeId", route.ownerNodeId(),
                "ownerEpoch", route.ownerEpoch(),
                "action", "限频触发路由表刷新；原请求不自动重发（可能非幂等）"));
        refreshSafely();
    }

    /** 当前路由表覆盖的用途（诊断）。 */
    public Set<String> readyPurposes() {
        return routes.keySet();
    }

    public long refreshCount() {
        return refreshCount.get();
    }

    public long failedRefreshCount() {
        return failedRefreshCount.get();
    }

    private static PeerCallReply rejected(String reason, String message) {
        return new PeerCallReply(PeerStatus.REJECTED, reason, new byte[0], message, Map.of());
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        scheduler.shutdownNow();
        refreshExecutor.shutdownNow();
        try {
            scheduler.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        logSink.log(LogLevel.INFO, EVENT_STOPPED, Logs.fields(
                "refreshCount", refreshCount.get(),
                "failedRefreshCount", failedRefreshCount.get(),
                "purposes", config.purposes()));
    }
}
