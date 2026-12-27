package com.zyd.game.crossserver;

import java.io.PrintStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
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

    public static final String EVENT_SHARD_FLUSH_FAILED = "crossserver.shard.flush.failed";

    public static final String EVENT_SHARD_UNKNOWN_PURPOSE = "crossserver.shard.unknown.purpose";

    /** 刷库重试中（交接路径）。 */
    public static final String EVENT_SHARD_FLUSH_RETRY = "crossserver.shard.flush.retry";

    /** 交接对账不一致（拒绝接客 + 请求回退）。 */
    public static final String EVENT_SHARD_VERIFY_FAILED = "crossserver.shard.verify.failed";

    /** 已把这一组退回交接前的持有者。 */
    public static final String EVENT_SHARD_REVERTED = "crossserver.shard.reverted";

    /** 巡检轮失败（续租/刷新指派抛异常）：记一条，别让调度线程死掉。 */
    public static final String EVENT_TICK_FAILED = "crossserver.lease.tick.failed";

    /** 交接刷库的最大尝试次数：交接是低频动作，宁可多等一秒也不要带着没刷完的状态上报 FLUSHED。 */
    private static final int FLUSH_ATTEMPTS = 3;

    /** 重试退避基数（毫秒），第 n 次等 n 倍。 */
    private static final long FLUSH_RETRY_BACKOFF_MS = 100L;

    private final CrossServerHostConfig config;

    private final Map<String, CrossFeatureModule> features;

    private final Map<String, FeatureRuntime> runtimes;

    private final Map<String, CrossActorDispatcher> dispatchers;

    private final LeaseRegistry leases;

    private final ShardedCrossServerRouter router;

    private final CrossShardCoordinator coordinator;

    private final GameServerGateway gateway;

    private final LogSink logSink;

    private final PrintStream out;

    private final ReentrantLock lifecycleLock = new ReentrantLock();

    private final ScheduledExecutorService scheduler;

    /**
     * 巡检协程执行器（虚拟线程）：{@code scheduler} 只负责触发，{@code coordinator.tick}
     * 内的控制面 / JDBC / HTTP 等待发生在虚拟线程上，不占用调度线程。
     */
    private final ExecutorService tickExecutor;

    /** 防重入：上一轮巡检未结束时跳过本轮触发。 */
    private final AtomicBoolean tickInFlight = new AtomicBoolean();

    private RpcServer rpcServer;

    private boolean started;

    public CrossServerHost(CrossServerHostConfig config, List<CrossFeatureModule> modules,
                           CrossShardCoordinator.ControlPort control, GameServerGateway gateway, LogSink logSink,
                           PrintStream out) {
        this.config = Objects.requireNonNull(config, "config");
        Objects.requireNonNull(modules, "modules");
        this.gateway = Objects.requireNonNull(gateway, "gateway");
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
        this.tickExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("crossserver-lease-tick-task-", 0).factory());
    }

    /** 回源三个通道（玩法通过 {@link WarZoneUnitContext#gateway()} 拿到的就是它）。 */
    public GameServerGateway gameServers() {
        return gateway;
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
            scheduler.scheduleWithFixedDelay(this::triggerTick,
                    config.renewIntervalMs(), config.renewIntervalMs(), TimeUnit.MILLISECONDS);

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

    /** 调度线程只触发；巡检主体投到虚拟线程执行器，并防重入。 */
    private void triggerTick() {
        if (!tickInFlight.compareAndSet(false, true)) {
            return;
        }
        try {
            tickExecutor.execute(() -> {
                try {
                    coordinator.tick(System.currentTimeMillis());
                } catch (RuntimeException e) {
                    // 巡检异常不能让巡检协程 / 调度线程死掉；下一轮仍要跑。
                    logSink.log(LogLevel.ERROR, EVENT_TICK_FAILED,
                            Logs.fields("nodeId", config.nodeId(),
                                    "error", e.getClass().getSimpleName() + " - " + e.getMessage()));
                } finally {
                    tickInFlight.set(false);
                }
            });
        } catch (RuntimeException e) {
            tickInFlight.set(false);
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
        int groupIndex = lease.groupIndex();
        ShardKey key = lease.key();
        try {
            // 顺序不能换（每一步都是「数据正确性」的一部分，2026-12-10 端到端实测踩过乱序的后果）：
            // 1) 先停受理：fence 之后路由层立刻回 NOT_OWNER，新请求不再进入本组；
            //    放在刷库之后就是「一边刷一边还在收」，那些写会丢。
            leases.fence(key);
            // 2) 通知业务进入收尾（清理"只对本期有效"的内存态、跑结算）。
            runtime.drainUnit(version, groupIndex);
            // 3) 静默：往该组的 shard Actor 排一个屏障任务并等它完成 ——
            //    此前已受理的请求都跑完了（Actor 对同一 key 串行）。没有这一步，
            //    flush 看不到正在执行的写，新主接管后那部分数据永久丢失。
            CrossActorDispatcher dispatcher = dispatchers.get(lease.purpose());
            if (dispatcher != null) {
                dispatcher.call(dispatcher.shardActor(groupIndex), () -> Boolean.TRUE);
            }
            // 4) 业务自己拆的桶也要静默（覆写了 routeActorKey 的玩法必须覆写 quiesce）。
            runtime.quiesceUnit(version, groupIndex);
            // 5) 刷库（有限重试：交接是低频动作，宁可多等一会儿也不要带着没刷完的状态上报 FLUSHED）。
            flushUnitWithRetry(runtime, lease);
            // 5b) 算对账摘要：新主装载后要用它校验自己拿到的状态（空串 = 该玩法不支持对账）。
            String digest = stateDigestOf(runtime, lease);
            // 6) 只有到这里才告诉控制面「可以交给新主」。失败时不上报，租约停在 MIGRATING，
            //    下一次续租会再走一遍本方法（重试刷库），期间该组已 fence，不会接新活。
            coordinator.reportFlushed(key, lease.ownerEpoch(), digest);
            // 7) 释放这一组（只这一组；槽内还有别的组就继续服务）。
            runtime.releaseUnit(version, groupIndex);
            coordinator.forget(key);
            logSink.log(LogLevel.INFO, EVENT_SHARD_DRAINED, Logs.fields(
                    "purpose", lease.purpose(),
                    "snapshotVersion", version,
                    "groupIndex", groupIndex,
                    "ownerEpoch", lease.ownerEpoch(),
                    "target", lease.targetNodeId()));
        } catch (RuntimeException e) {
            logSink.log(LogLevel.ERROR, EVENT_SHARD_FLUSH_FAILED, Logs.fields(
                    "purpose", lease.purpose(),
                    "snapshotVersion", version,
                    "groupIndex", groupIndex,
                    "ownerEpoch", lease.ownerEpoch(),
                    "error", e.getClass().getSimpleName() + " - " + e.getMessage(),
                    "next", "该组已停止接客且未上报 FLUSHED：下一次续租会重试；数据保持旧主一侧的已刷状态"));
        }
    }

    /**
     * 刷这一组的库，失败重试有限次。
     *
     * @throws RuntimeException 用尽重试后仍失败（调用方不得上报 FLUSHED）
     */
    private void flushUnitWithRetry(FeatureRuntime runtime, ShardLease lease) {        RuntimeException last = null;
        for (int attempt = 1; attempt <= FLUSH_ATTEMPTS; attempt++) {
            try {
                runtime.flushUnit(lease.snapshotVersion(), lease.groupIndex());
                return;
            } catch (RuntimeException e) {
                last = e;
                logSink.log(LogLevel.WARN, EVENT_SHARD_FLUSH_RETRY, Logs.fields(
                        "purpose", lease.purpose(),
                        "snapshotVersion", lease.snapshotVersion(),
                        "groupIndex", lease.groupIndex(),
                        "attempt", attempt,
                        "maxAttempts", FLUSH_ATTEMPTS,
                        "error", e.getClass().getSimpleName() + " - " + e.getMessage()));
                sleepUninterruptibly(FLUSH_RETRY_BACKOFF_MS * attempt);
            }
        }
        throw last == null ? new IllegalStateException("刷库重试逻辑异常：没有异常也没有成功") : last;
    }

    /** 读该组的状态摘要；读取失败按「不支持对账」处理（不能因为摘要算不出就不交接）。 */
    private String stateDigestOf(FeatureRuntime runtime, ShardLease lease) {
        try {
            return runtime.stateDigestOf(lease.snapshotVersion(), lease.groupIndex());
        } catch (RuntimeException e) {
            logSink.log(LogLevel.WARN, EVENT_SHARD_FLUSH_FAILED, Logs.fields(
                    "purpose", lease.purpose(),
                    "snapshotVersion", lease.snapshotVersion(),
                    "groupIndex", lease.groupIndex(),
                    "error", "算对账摘要失败（按不支持对账继续）：" + e.getClass().getSimpleName()
                            + " - " + e.getMessage()));
            return "";
        }
    }

    private static void sleepUninterruptibly(long ms) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
        while (System.nanoTime() < deadline) {
            try {
                Thread.sleep(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            } catch (InterruptedException e) {
                // 交接不能因为被中断就跳过刷库：恢复中断标记并继续等。
                Thread.currentThread().interrupt();
                return;
            }
        }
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
                    zoneIds, lease.ownerEpoch(), features.get(lease.purpose()).lifecycleType(), gateway);
            WarZoneUnit unit = features.get(lease.purpose()).createUnit(context);
            unit.onLoad();
            // 交接对账：旧主给了摘要就必须先校验，一致才注册单元。
            // 不注册 = router 拿不到 unit → 回 NOT_OWNER → 绝不会用未校验的数据接客。
            if (lease.hasStateDigest() && !verifyHandoff(runtime, lease, unit)) {
                return;
            }
            slot.registerUnit(lease.groupIndex(), unit);
            logSink.log(LogLevel.INFO, EVENT_SHARD_LOADED, Logs.fields(
                    "purpose", lease.purpose(), "snapshotVersion", version,
                    "groupIndex", lease.groupIndex(), "ownerEpoch", lease.ownerEpoch(),
                    "zones", zoneIds.size(),
                    "verified", lease.hasStateDigest()));
        }
        runtime.activate(version);
    }

    /**
     * 交接对账。不一致时把这一组退回交接前的持有者，并且<b>不注册单元</b>。
     *
     * @return true = 校验通过（可以接客）
     */
    private boolean verifyHandoff(FeatureRuntime runtime, ShardLease lease, WarZoneUnit unit) {
        long version = lease.snapshotVersion();
        int groupIndex = lease.groupIndex();
        String expected = lease.stateDigest();
        boolean ok;
        try {
            ok = unit.onVerifyHandoff(expected);
        } catch (RuntimeException e) {
            ok = false;
            logSink.log(LogLevel.ERROR, EVENT_SHARD_VERIFY_FAILED, Logs.fields(
                    "purpose", lease.purpose(), "snapshotVersion", version, "groupIndex", groupIndex,
                    "ownerEpoch", lease.ownerEpoch(),
                    "error", "对账钩子抛异常（按不一致处理）：" + e.getClass().getSimpleName()
                            + " - " + e.getMessage()));
        }
        if (ok) {
            return true;
        }
        String reason = "对账不一致（expectedDigest=" + expected + "，actualDigest=" + safeDigest(unit)
                + "）：拒绝接客并请求回退";
        logSink.log(LogLevel.ERROR, EVENT_SHARD_VERIFY_FAILED, Logs.fields(
                "purpose", lease.purpose(), "snapshotVersion", version, "groupIndex", groupIndex,
                "ownerEpoch", lease.ownerEpoch(), "reason", reason));
        try {
            unit.onUnload();
        } catch (RuntimeException e) {
            // 释放失败不改变结论：这一组本来就不接客
        }
        Optional<String> backTo = coordinator.revertHandoff(lease.key(), lease.ownerEpoch(), reason);
        logSink.log(backTo.isPresent() ? LogLevel.WARN : LogLevel.ERROR, EVENT_SHARD_REVERTED, Logs.fields(
                "purpose", lease.purpose(), "snapshotVersion", version, "groupIndex", groupIndex,
                "ownerEpoch", lease.ownerEpoch(),
                "revertedTo", backTo.orElse("（控制面拒绝回退）"),
                "reason", reason));
        // 本地忘掉这一组：下一次续租会拿到「已归别人」的结论，不会继续尝试服务。
        coordinator.forget(lease.key());
        return false;
    }

    private static String safeDigest(WarZoneUnit unit) {
        try {
            return unit.stateDigest();
        } catch (RuntimeException e) {
            return "（算不出）";
        }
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
                tickExecutor.shutdownNow();
                return;
            }
            started = false;
            scheduler.shutdownNow();
            tickExecutor.shutdownNow();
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