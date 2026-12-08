package com.zyd.game.crossserver;

import java.io.PrintStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.actor.ActorKey;
import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.misc.warzone.placement.ShardKey;
import com.zyd.game.misc.warzone.placement.ShardLease;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.crossserver.CrossServerHandler;
import com.zyd.game.rpc.crossserver.CrossServerRouting;
import com.zyd.game.rpc.peer.PeerCallServer;

/**
 * <b>跨服宿主</b>：装载多个 purpose 的多个逻辑战区，按租约接活，按指令停写。
 *
 * <h2>启动顺序</h2>
 * <ol>
 *   <li>校验配置与模块（每个配置的 purpose 必须有模块，反之亦然）；</li>
 *   <li>向控制面注册并确认代次，拉取本节点应承接的分片；</li>
 *   <li>逐个创建单元（{@code onLoad}）并激活版本槽；</li>
 *   <li>再开 gRPC —— 反过来的话，端口一开就可能有请求进来，而单元还没装载；</li>
 *   <li>最后启动续租巡检。</li>
 * </ol>
 *
 * <h2>关闭顺序</h2>
 * 停巡检 → 关 gRPC（不再接新请求）→ 逐槽「收尾 → 刷库 → 卸载」→ 关 Actor 模块。
 * 先关巡检是为了不再产生新的租约状态变化；先关 gRPC 是为了让刷库期间没有新写入。
 *
 * <h2>为什么 {@code READY} 直写流</h2>
 * 与 {@code CrossServerProcess} 同一条理由：它是给脚本与自动化解析的<b>协议行</b>，
 * 框架日志走 appender，可能落文件，脚本不能依赖它。
 *
 * <h2>并发</h2>
 * 生命周期由 {@link ReentrantLock} 串行化；{@code close()} 可重复调用。
 */
public final class CrossServerHost implements AutoCloseable, CrossShardCoordinator.Listener {

    /** 给脚本解析的就绪行前缀；改它等于改协议。 */
    public static final String READY_PREFIX = "[CrossServerHost] READY ";

    public static final String STOPPED_PREFIX = "[CrossServerHost] STOPPED ";

    public static final String EVENT_STARTED = "crossserver.host.started";

    public static final String EVENT_STOPPED = "crossserver.host.stopped";

    public static final String EVENT_SHARD_LOADED = "crossserver.shard.loaded";

    public static final String EVENT_SHARD_DRAINED = "crossserver.shard.drained";

    public static final String EVENT_SHARD_FLUSH_FAILED = "crossserver.shard.flush_failed";

    public static final String EVENT_SHARD_UNKNOWN_PURPOSE = "crossserver.shard.unknown_purpose";

    private final CrossServerHostConfig config;

    private final Map<String, CrossFeatureModule> features;

    private final Map<String, FeatureRuntime> runtimes;

    private final Map<String, CrossActorDispatcher> dispatchers;

    private final LeaseRegistry leases;

    private final ShardedCrossServerRouter router;

    private final CrossShardCoordinator coordinator;

    private final LogSink logSink;

    private final PrintStream out;

    private final ReentrantLock lifecycleLock = new ReentrantLock();

    private final ScheduledExecutorService scheduler;

    private RpcServer rpcServer;

    private boolean started;

    public CrossServerHost(CrossServerHostConfig config, List<CrossFeatureModule> modules,
                           CrossShardCoordinator.ControlPort control, LogSink logSink, PrintStream out) {
        this.config = Objects.requireNonNull(config, "config");
        Objects.requireNonNull(modules, "modules");
        this.logSink = Objects.requireNonNull(logSink, "logSink");
        this.out = Objects.requireNonNull(out, "out");

        Map<String, CrossFeatureModule> byPurpose = new LinkedHashMap<>();
        for (CrossFeatureModule module : modules) {
            CrossFeatureModule previous = byPurpose.put(module.purpose(), module);
            if (previous != null) {
                throw new IllegalArgumentException("两个模块声明了同一个 purpose=" + module.purpose());
            }
        }
        for (String purpose : config.purposes()) {
            if (!byPurpose.containsKey(purpose)) {
                throw new IllegalArgumentException("配置启用了 purpose=" + purpose + " 但没有对应模块"
                        + "（已装：" + byPurpose.keySet() + "）");
            }
        }
        for (String purpose : byPurpose.keySet()) {
            if (!config.purposes().contains(purpose)) {
                throw new IllegalArgumentException("模块 purpose=" + purpose + " 不在配置的 purposes 里"
                        + "（配置：" + config.purposes() + "）：漏配会让这个玩法的分片永远装不进来");
            }
        }
        this.features = Map.copyOf(byPurpose);

        Map<String, FeatureRuntime> runtimeMap = new LinkedHashMap<>();
        Map<String, CrossActorDispatcher> dispatcherMap = new LinkedHashMap<>();
        for (CrossFeatureModule module : features.values()) {
            runtimeMap.put(module.purpose(), new FeatureRuntime(module.purpose(), module.lifecycleType()));
            dispatcherMap.put(module.purpose(), new CrossActorDispatcher(module.purpose()));
        }
        this.runtimes = Map.copyOf(runtimeMap);
        this.dispatchers = Map.copyOf(dispatcherMap);

        this.leases = new LeaseRegistry(config.leaseTtlMs(), System.currentTimeMillis());
        this.router = new ShardedCrossServerRouter(runtimes, leases);
        this.coordinator = new CrossShardCoordinator(config.nodeId(), config.fenceLeadMs(), control, leases, this,
                logSink, System::currentTimeMillis);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "crossserver-lease-tick");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** 启动；返回实际监听端口。 */
    public int start() {
        lifecycleLock.lock();
        try {
            if (started) {
                return rpcServer == null ? -1 : rpcServer.port();
            }
            // 先绑端口再注册：listenPort=0 时只有绑完才知道真实端口，而注册要广播这个端口。
            // 提前开端口是安全的：租约还没下来，路由会以 NOT_OWNER 拒绝一切请求。
            rpcServer = RpcServer.start(config.listenPort(),
                    new PeerCallServer(CrossServerRouting.wrap(router, handlers())).bind());
            try {
                coordinator.bootstrap(config.nodeInfo(1L, rpcServer.port()));

                for (FeatureRuntime runtime : runtimes.values()) {
                    for (VersionSlot slot : runtime.slots()) {
                        if (slot.state() == VersionSlot.State.NEW) {
                            runtime.activate(slot.snapshotVersion());
                        }
                    }
                }
            } catch (RuntimeException e) {
                // 注册/装载失败要把已经绑上的端口收回去，否则重试时一直报端口占用。
                rpcServer.close();
                rpcServer = null;
                throw e;
            }
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    coordinator.tick(System.currentTimeMillis());
                } catch (RuntimeException e) {
                    // 巡检异常不能让调度线程死掉；下一轮仍要跑。
                    logSink.log(LogLevel.ERROR, "crossserver.lease.tick_failed",
                            Logs.fields("nodeId", config.nodeId(),
                                    "error", e.getClass().getSimpleName() + " - " + e.getMessage()));
                }
            }, config.renewIntervalMs(), config.renewIntervalMs(), TimeUnit.MILLISECONDS);

            started = true;
            logSink.log(LogLevel.INFO, EVENT_STARTED, Logs.fields(
                    "nodeId", config.nodeId(),
                    "role", config.role(),
                    "purposes", config.purposes(),
                    "listenPort", rpcServer.port(),
                    "shards", coordinator.shards().size(),
                    "leaseTtlMs", config.leaseTtlMs(),
                    "renewIntervalMs", config.renewIntervalMs()));
            out.println(READY_PREFIX + "nodeId=" + config.nodeId() + " listenPort=" + rpcServer.port()
                    + " purposes=" + String.join(",", config.purposes())
                    + " shards=" + coordinator.shards().size());
            return rpcServer.port();
        } finally {
            lifecycleLock.unlock();
        }
    }

    @Override
    public void onGranted(ShardLease lease) {
        loadShard(lease);
    }

    @Override
    public void onDrain(ShardLease lease) {
        FeatureRuntime runtime = runtimes.get(lease.purpose());
        if (runtime == null) {
            return;
        }
        long version = lease.snapshotVersion();
        ShardKey key = lease.key();
        try {
            runtime.drain(version);
            runtime.flush(version);
        } catch (RuntimeException e) {
            // 刷库失败：不上报 FLUSHED（上报了控制面就会交给新主，而数据还没落）。
            logSink.log(LogLevel.ERROR, EVENT_SHARD_FLUSH_FAILED, Logs.fields(
                    "purpose", lease.purpose(),
                    "snapshotVersion", version,
                    "groupIndex", lease.groupIndex(),
                    "ownerEpoch", lease.ownerEpoch(),
                    "error", e.getClass().getSimpleName() + " - " + e.getMessage()));
            return;
        }
        coordinator.reportFlushed(key, lease.ownerEpoch());
        leases.fence(key);
        runtime.unload(version);
        coordinator.forget(key);
        logSink.log(LogLevel.INFO, EVENT_SHARD_DRAINED, Logs.fields(
                "purpose", lease.purpose(),
                "snapshotVersion", version,
                "groupIndex", lease.groupIndex(),
                "ownerEpoch", lease.ownerEpoch(),
                "target", lease.targetNodeId()));
    }

    @Override
    public void onFence(ShardLease lease) {
        leases.fence(lease.key());
        FeatureRuntime runtime = runtimes.get(lease.purpose());
        if (runtime != null) {
            runtime.fence(lease.snapshotVersion());
            runtime.forget(lease.snapshotVersion());
        }
        coordinator.forget(lease.key());
    }

    @Override
    public void onLocallyFenced() {
        for (FeatureRuntime runtime : runtimes.values()) {
            for (VersionSlot slot : runtime.slots()) {
                runtime.fence(slot.snapshotVersion());
                runtime.forget(slot.snapshotVersion());
            }
        }
    }

    private void loadShard(ShardLease lease) {
        FeatureRuntime runtime = runtimes.get(lease.purpose());
        if (runtime == null) {
            logSink.log(LogLevel.WARN, EVENT_SHARD_UNKNOWN_PURPOSE, Logs.fields(
                    "purpose", lease.purpose(), "nodeId", config.nodeId(),
                    "reason", "承载方案把该组派给了本节点，但本节点没有启用这个玩法"));
            return;
        }
        long version = lease.snapshotVersion();
        VersionSlot slot = runtime.slot(version)
                .filter(existing -> existing.state() != VersionSlot.State.UNLOADED)
                .orElseGet(() -> {
                    runtime.forget(version);
                    return runtime.slotFor(version);
                });
        if (slot.unit(lease.groupIndex()).isEmpty()) {
            List<Integer> zoneIds = coordinator.zoneIdsOf(lease.key());
            if (zoneIds.isEmpty()) {
                logSink.log(LogLevel.ERROR, CrossShardCoordinator.EVENT_MISSING_ZONES, Logs.fields(
                        "purpose", lease.purpose(), "snapshotVersion", version,
                        "groupIndex", lease.groupIndex(),
                        "reason", "控制面没有给出该组的成员区服：拒绝装载（带着空成员装载会发布出空战区）"));
                return;
            }
            WarZoneUnitContext context = new WarZoneUnitContext(lease.purpose(), version, lease.groupIndex(),
                    zoneIds, lease.ownerEpoch(), features.get(lease.purpose()).lifecycleType());
            WarZoneUnit unit = features.get(lease.purpose()).createUnit(context);
            unit.onLoad();
            slot.registerUnit(lease.groupIndex(), unit);
            logSink.log(LogLevel.INFO, EVENT_SHARD_LOADED, Logs.fields(
                    "purpose", lease.purpose(), "snapshotVersion", version,
                    "groupIndex", lease.groupIndex(), "ownerEpoch", lease.ownerEpoch(),
                    "zones", zoneIds.size()));
        }
        runtime.activate(version);
    }

    /** 把每个模块登记的操作包成「先路由、再投递到该组 Actor」的跨服业务处理器。 */
    private Map<String, CrossServerHandler> handlers() {
        Map<String, CrossServerHandler> handlers = new LinkedHashMap<>();
        for (CrossFeatureModule module : features.values()) {
            for (Map.Entry<String, CrossServerHandler> entry : module.operations().entrySet()) {
                CrossServerHandler previous = handlers.put(entry.getKey(), entry.getValue());
                if (previous != null) {
                    throw new IllegalStateException("操作名重复：" + entry.getKey()
                            + "（两个模块登记了同一个名字，路由无法判断该交给谁）");
                }
            }
        }
        Map<String, CrossServerHandler> wrapped = new LinkedHashMap<>();
        for (Map.Entry<String, CrossServerHandler> entry : handlers.entrySet()) {
            CrossServerHandler business = entry.getValue();
            wrapped.put(entry.getKey(), call -> {
                WarZoneUnit unit = (WarZoneUnit) call.route().attachment();
                String purpose = call.requestContext().get(ShardedCrossServerRouter.CONTEXT_PURPOSE);
                CrossActorDispatcher dispatcher = dispatchers.get(purpose);
                if (dispatcher == null) {
                    throw new IllegalStateException("路由已通过但 purpose 没有对应 dispatcher：" + purpose);
                }
                ActorKey shardActor = dispatcher.shardActor(call.route().shardId());
                ActorKey actorKey = unit.routeActorKey(shardActor, call.operation(), call.payload());
                return dispatcher.call(actorKey, () -> {
                    try {
                        return business.handle(call);
                    } catch (RuntimeException e) {
                        throw e;
                    } catch (Exception e) {
                        // 业务处理器允许抛受检异常；Actor 的 Supplier 不接受，就地转成运行期异常并带上操作名。
                        throw new IllegalStateException("跨服操作失败：" + call.operation(), e);
                    }
                });
            });
        }
        return wrapped;
    }

    @Override
    public void close() {
        lifecycleLock.lock();
        try {
            if (!started) {
                scheduler.shutdownNow();
                return;
            }
            started = false;
            scheduler.shutdownNow();
            if (rpcServer != null) {
                rpcServer.close();
                rpcServer = null;
            }
            for (FeatureRuntime runtime : runtimes.values()) {
                try {
                    runtime.flushAndUnloadAll();
                } catch (RuntimeException e) {
                    // 关服刷库失败只能记日志：此时已经没有重试窗口，数据在 spill/outbox 里由业务兜底。
                    logSink.log(LogLevel.ERROR, EVENT_SHARD_FLUSH_FAILED, Logs.fields(
                            "purpose", runtime.purpose(),
                            "error", e.getClass().getSimpleName() + " - " + e.getMessage()));
                }
            }
            for (CrossActorDispatcher dispatcher : dispatchers.values()) {
                dispatcher.shutdown();
            }
            logSink.log(LogLevel.INFO, EVENT_STOPPED, Logs.fields("nodeId", config.nodeId()));
            out.println(STOPPED_PREFIX + "nodeId=" + config.nodeId());
        } finally {
            lifecycleLock.unlock();
        }
    }
}
