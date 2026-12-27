package com.zyd.game.gameserver.zone.placement;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.user.item.UserItemWriteGate;
import com.zyd.game.gameserver.writebehind.FlushRuntime;
import com.zyd.game.gameserver.zone.NodeIdConfig;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.gameserver.zone.ZoneUnit;
import com.zyd.game.misc.writebehind.FlushRegistry;

/**
 * <b>归属与切主排空扩展</b>：安装按合服单元的归属快照，并周期执行
 * {@code DRAINING → 踢人 / 刷库 / 上报 FLUSHED}。
 *
 * <p><b>yaml 顺序</b>：必须先于 {@code PeerExtension} init —— 后者构造按用户投递路由时读取
 * {@link PlacementRuntime#current()}；应位于 {@code ItemStoreExtension} 之后，使排空刷库时
 * {@link FlushRuntime} 已安装。destroy 按 yaml 逆序：peer / mailbox 等入站先停，随后停本扩展的
 * 排空调度与归属快照，最后才由 item 扩展排空关池。
 *
 * <p><b>失败语义保持不变</b>：资源库连接不可用在 try 之外直接抛出（进程不能带着「归属靠猜」
 * 继续启动）；归属快照自身启动失败则记录 ERROR 并回落静态 {@code ZoneUnit.NodeId}，不挡登录。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程单次调用；
 * 排空 tick 在独立 daemon 单线程上运行。
 */
public final class PlacementExtension extends Extension {

    /**
     * 关服 / 切主排空预算（毫秒）：8 秒。失败后仍有 item-flush-spill 落盘兜底，
     * 但刷库失败或超时绝不能上报 FLUSHED。
     */
    private static final long FLUSH_DRAIN_BUDGET_MS = 8_000L;

    /**
     * 归属快照刷新间隔：2 秒。切主链路需要尽快看到 DRAINING；资源库只有几十行，查询开销可忽略。
     */
    private static final long PLACEMENT_REFRESH_INTERVAL_MS = 2_000L;

    /** 当前归属快照；null = 未启动或启动失败。 */
    private PlacementRuntime placementRuntime;

    /** 按单元排空的协调器；null = 未启动。 */
    private DrainCoordinator drainCoordinator;

    private ScheduledExecutorService drainScheduler;

    private ScheduledFuture<?> drainFuture;

    /** 引擎反射构造签名必须是 {@code (int id)}。 */
    public PlacementExtension(int id) {
        super(id);
    }

    @Override
    public void init() {
        int localNodeId = NodeIdConfig.configured().orElse(0);
        // 资源库是基础设施：连接失败不回退成静态拓扑。
        Db resourceDb = resourceDb();
        PlacementRuntime runtime = null;
        boolean installed = false;
        try {
            PlacementSource source = placementSource(resourceDb);
            runtime = PlacementRuntime.production(source, PLACEMENT_REFRESH_INTERVAL_MS, localNodeId);
            runtime.start();
            PlacementRuntime.install(runtime);
            installed = true;
            startDrain(runtime, resourceDb);
            placementRuntime = runtime;
            EngineLogger.defaultLog.info("<PlacementExtension> 归属快照已启动：source={} localNodeId={} "
                            + "refreshMs={}（按合服单元归属，不按用户；无租约行时回落 ZoneUnit.NodeId；"
                            + "管理命令 placement_info 可查）",
                    source.name(), localNodeId, PLACEMENT_REFRESH_INTERVAL_MS);
        } catch (RuntimeException e) {
            stopDrainScheduler();
            if (runtime != null) {
                runtime.stop();
            }
            if (installed) {
                PlacementRuntime.uninstall();
            }
            placementRuntime = null;
            EngineLogger.defaultLog.error("<PlacementExtension> 归属快照启动失败，路由回落到静态 NodeId"
                    + "（行为与接入前一致）：{}", e.getMessage(), e);
        }
    }

    @Override
    public void destroy() {
        stopDrainScheduler();
        PlacementRuntime current = placementRuntime;
        placementRuntime = null;
        PlacementRuntime.uninstall();
        if (current != null) {
            current.stop();
        }
    }

    /**
     * 资源库连接。连不上就是启动失败：区服拓扑、归属与业务配置都依赖它。
     */
    private Db resourceDb() {
        try {
            return DbManager.getInstance().getDb(DbNames.RESOURCE);
        } catch (RuntimeException e) {
            throw new IllegalStateException("<PlacementExtension> 资源库连接不可用，进程无法启动："
                    + e.getMessage(), e);
        }
    }

    /**
     * 优先使用 {@code ZoneUnit.NodeId + game_unit_lease}；表不存在时由
     * {@link LeaseAwarePlacementSource} 回落静态归属，不视为启动失败。
     */
    private PlacementSource placementSource(Db resourceDb) {
        if (resourceDb == null) {
            return new StaticPlacementSource(ZoneService.instance::getTopologySnapshot,
                    System::currentTimeMillis);
        }
        return new LeaseAwarePlacementSource(ZoneService.instance::getTopologySnapshot, resourceDb,
                System::currentTimeMillis);
    }

    /**
     * DRAINING → 踢人 / 等会话走完 / 刷库 / 上报 FLUSHED；FENCED → 踢人但不刷库。
     * 踢人走正常下线链，避免绕过在线记录、审计与对象回收。
     */
    private void startDrain(PlacementRuntime runtime, Db resourceDb) {
        int localNodeId = runtime.localNodeId();
        DrainCoordinator.UnitViews unitViews = unitId -> {
            ZoneUnit unit = ZoneService.instance.getZoneUnitSilently(unitId);
            if (unit == null) {
                return null;
            }
            return new DrainCoordinator.UnitView() {
                @Override
                public int onlineUsers() {
                    return unit.getOnlineUsers().size();
                }

                @Override
                public void evictAll(String prompt) {
                    for (Long userId : unit.getOnlineUserIdList()) {
                        // 迁移踢人不撤销 token：玩家要凭原会话重连到新主。
                        UserService.instance.kickOutUserForPlacementDrain(userId, prompt);
                    }
                }
            };
        };
        // M1：按单元刷库（只落目标单元的待落库内容与在线用户），不再为其他单元触发全服刷库。
        DrainCoordinator.FlushAction flush = unitId -> UserItemWriteGate.runInDrainBarrier(() -> {
            FlushRuntime.registry().ifPresent(registry -> {
                java.util.function.LongPredicate belongsToUnit = userId -> ZoneService.instance
                        .getTopologySnapshot().unitIdOfUserAnywhere(userId).orElse(-1) == unitId;
                for (String module : registry.names()) {
                    registry.flushUnitNow(module, unitId, belongsToUnit);
                }
            });
            UserService.instance.drainOnlineUsersForUnit(unitId, FLUSH_DRAIN_BUDGET_MS);
        });
        PlacementLeaseWriter writer = resourceDb == null
                ? (unitId, epoch) -> false
                : new JdbcPlacementLeaseWriter(resourceDb, System::currentTimeMillis);
        DrainCoordinator.EventSink events = (warning, message) -> {
            if (warning) {
                EngineLogger.defaultLog.warn(message);
            } else {
                EngineLogger.defaultLog.info(message);
            }
        };
        DrainCoordinator coordinator = new DrainCoordinator(localNodeId, unitViews, flush, writer,
                runtime.stats(), DrainCoordinator.Config.defaults(), System::currentTimeMillis, events,
                unitId -> ZoneService.instance.handoverUnit(unitId),
                (unitId, ownerNodeId, ownerEpoch) -> runtime.fenceLocally(unitId, ownerNodeId, ownerEpoch));
        drainCoordinator = coordinator;
        drainScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "<drain-coordinator>");
            thread.setDaemon(true);
            return thread;
        });
        drainFuture = drainScheduler.scheduleWithFixedDelay(() -> tickDrain(coordinator),
                1L, 1L, TimeUnit.SECONDS);
        EngineLogger.defaultLog.info("<PlacementExtension> 排空协调器已启动：1 秒一轮，"
                + "DRAINING → 踢人/刷库/上报 FLUSHED（超时不报）");
    }

    private void tickDrain(DrainCoordinator coordinator) {
        PlacementRuntime runtime = placementRuntime;
        if (runtime == null) {
            return;
        }
        try {
            boolean reload = coordinator.tick(runtime.snapshot(), System.currentTimeMillis());
            if (reload) {
                try {
                    ZoneService.instance.reloadZonesNow();
                } catch (RuntimeException e) {
                    EngineLogger.defaultLog.warn("<PlacementExtension> 归属变化后重载区服失败"
                            + "（下一轮热更会重试）：{}", e.getMessage());
                }
            }
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.error("<DrainCoordinator> tick 失败（下一轮重试）：{}", e.getMessage(), e);
        }
    }

    private void stopDrainScheduler() {
        ScheduledFuture<?> future = drainFuture;
        drainFuture = null;
        if (future != null) {
            future.cancel(false);
        }
        ScheduledExecutorService scheduler = drainScheduler;
        drainScheduler = null;
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
        drainCoordinator = null;
    }
}
