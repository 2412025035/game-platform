package com.zyd.game.gameserver.runtime;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.event.Subscribe;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.SessionCloseEvent;
import com.zyd.game.gameserver.crossserver.CrossServerGateway;
import com.zyd.game.gameserver.crossserver.CrossServerRuntime;
import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway;
import com.zyd.game.gameserver.crossserver.CrossServerRouterRuntime;
import com.zyd.game.gameserver.module.activity.ConfigHandshakeListeners;
import com.zyd.game.gameserver.module.item.JsonlItemCatalog;
import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SchedulerManager;
import com.zyd.game.gameserver.user.UserCommandListeners;
import com.zyd.game.gameserver.user.UserRuntime;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.user.item.CommandJournalSink;
import com.zyd.game.gameserver.user.item.CommandRow;
import com.zyd.game.gameserver.user.item.ItemFlushTarget;
import com.zyd.game.gameserver.user.item.ItemSnapshot;
import com.zyd.game.gameserver.user.item.ItemStoreConfig;
import com.zyd.game.gameserver.user.item.JdbcItemCommandRecordStore;
import com.zyd.game.gameserver.user.item.JournalItemAuditStore;
import com.zyd.game.gameserver.user.item.JournalItemCommandRecordStore;
import com.zyd.game.gameserver.user.item.LedgerJournalSink;
import com.zyd.game.gameserver.user.item.LedgerRow;
import com.zyd.game.gameserver.user.item.SnapshotItemStore;
import com.zyd.game.gameserver.user.item.UserItemExchangeService;
import com.zyd.game.gameserver.user.item.UserItemRuntime;
import com.zyd.game.gameserver.user.item.UserItemService;
import com.zyd.game.gameserver.user.mail.MailListeners;
import com.zyd.game.gameserver.user.mail.MailboxRuntime;
import com.zyd.game.gameserver.warzone.EngineLogSink;
import com.zyd.game.gameserver.warzone.WarZoneGameModule;
import com.zyd.game.gameserver.warzone.WarZoneRuntime;
import com.zyd.game.gameserver.writebehind.FlushRuntime;
import com.zyd.game.gameserver.writebehind.GameParamsFlushSource;
import com.zyd.game.gameserver.zone.NodeIdConfig;
import com.zyd.game.gameserver.zone.ZoneUnit;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.gameserver.zone.placement.DrainCoordinator;
import com.zyd.game.gameserver.zone.placement.JdbcPlacementLeaseWriter;
import com.zyd.game.gameserver.zone.placement.LeaseAwarePlacementSource;
import com.zyd.game.gameserver.zone.placement.PlacementLeaseWriter;
import com.zyd.game.gameserver.zone.placement.PlacementRuntime;
import com.zyd.game.gameserver.zone.placement.PlacementSource;
import com.zyd.game.gameserver.zone.placement.StaticPlacementSource;
import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;
import com.zyd.game.misc.storage.append.JournalCodec;
import com.zyd.game.misc.storage.append.Outbox;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;
import com.zyd.game.misc.writebehind.FlushRegistry;
import com.zyd.game.misc.writebehind.FlushSpill;

import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * <b>自有引擎上的进程级组合根</b>：装 user 端口与命令、起战区模块与跨服网关、装配物品写路径，
 * 关服时逆序拆掉。互调服务端已迁到 {@code PeerExtension}。
 *
 * <p><b>它做的五件事</b>：
 * <ol>
 *   <li><b>装 user 端口并初始化模块</b>（{@link UserRuntime#install}）：三个端口（关会话 / 回包与踢人 /
 *       登录串行驱动）必须在模块初始化之前装好 —— 否则 {@code UserManager} 的定时任务或登录路径
 *       可能在装好之前就用到默认的外部实现；</li>
 *   <li><b>注册用户命令监听器</b>（{@link UserCommandListeners}）：四条命令的实现在 {@code user} 包里
 *       （要用包内类型），这里只通过引擎的 {@code addListeners} 把它们登记到分发器；</li>
 *   <li><b>起战区模块</b>（{@link WarZoneGameModule}）：把发布侧的快照拉进本地缓存；</li>
 *   <li><b>起跨服网关</b>（{@link CrossServerGateway}）：持有到跨服进程的连接，并登记到
 *       {@link CrossServerRuntime} —— 业务与排障命令拿不到本扩展实例（{@code ServerContext} 没有
 *       「按类型取扩展」），登记处是它们唯一的取用方式；</li>
 *   <li><b>装配物品写路径</b>（{@link UserItemRuntime}）：余额快照、追加日志与 write-behind 刷库。
 *       互调服务端在 {@code PeerExtension} 里，它在本扩展之后 init，因此登记物品操作时能读到这里的
 *       装配结果；关服时按 yaml 逆序先停互调入站，再由本类排空物品写路径。</li>
 * </ol>
 *
 * <p><b>为什么这三个可选模块「失败只记 ERROR、不打断启动」</b>：本扩展的 {@code init()} 一旦抛异常，
 * 引擎会记 {@code extension init error} 并<b>继续</b>启动 —— 而 user 端口与初始化此时已经做完。
 * 也就是说「抛」既不能让进程起不来，又会让人以为问题在 user 模块。所以显式 catch 并记 ERROR：
 * 登录不受影响，日志里能一眼看到是哪个模块没起来。
 *
 * <p><b>启动顺序与关闭顺序相反</b>：user → 战区 → 跨服 → 归属 → 物品；
 * 关闭是 物品 → 归属 → 跨服 → 战区 → user（互调服务端由 {@code PeerExtension} 按 yaml 逆序更早关闭）。
 * 反过来的话，刷新线程 / 网关可能在依赖已经拆掉之后还跑一轮。
 *
 * <p><b>会话关闭</b>：{@code @Subscribe} 方法必须在本类（引擎只扫描扩展实例上的订阅），
 * 但清理逻辑在 {@link UserRuntime#onSessionClose}（与外部路径共用同一份）。
 *
 * <p><b>构造签名必须是 {@code (int id)}</b>：引擎用 {@code getDeclaredConstructor(int.class)} 反射创建扩展
 * （2026-10-30 实测；{@code extension.yaml} 里那句「无参构造」是错的）。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用；
 * 订阅方法在会话 lane 上按会话串行执行。本类只在生命周期线程上写字段。
 */
public final class EngineRuntimeExtension extends Extension {

    private ServerContext serverContext;

    /** 运行时引擎（拿 {@code ExtensionManager} 与 {@code TransportManager} 用）。 */
    private GameServerEngine engine;

    /**
     * 战区模块；{@code null} = 未配置（{@code -Dcom.zyd.game.warzone.gameConfigPath} 没设）
     * 或启动失败（已记 ERROR）。
     */
    private WarZoneGameModule warZoneModule;

    /**
     * 跨服网关；{@code null} = 未配置（{@code -Dcom.zyd.game.crossserver.clientConfigPath} 没设）
     * 或启动失败（已记 ERROR）。
     */
    private CrossServerGateway crossServerGateway;

    /** 多路跨服网关（按承载方案路由；{@code null} = 未配置 {@code -D...routerConfigPath}）。 */
    private CrossServerRouterGateway crossServerRouterGateway;

    /**
     * 合服单元归属快照（P0 只读）；{@code null} = 没起来（区服还没加载完等）。
     *
     * <p>它先于 {@code PeerExtension} 安装：按用户投递的路由要读它。
     * 没起来时路由回落到静态 {@code ZoneUnit.NodeId}，行为与 P0 之前一致。
     */
    private PlacementRuntime placementRuntime;

    /** 按单元排空的协调器；{@code null} = 归属快照没起来（没有租约可排空）。 */
    private DrainCoordinator drainCoordinator;

    /** 排空协调器的调度线程（daemon，1 秒一轮）。 */
    private ScheduledExecutorService drainScheduler;

    private ScheduledFuture<?> drainFuture;

    /** 物品库配置（{@code null} = 未配置）。只由互调入站操作使用。 */
    private ItemStoreConfig itemStoreConfig;

    /**
     * 物品余额快照（{@code null} = 没有物品库）；与 {@link #itemStoreConfig} 同生命周期。
     *
     * <p>它是缓存权威：读与写都只碰它，刷库线程按 {@code item.flushIntervalMs} 把它写回库。
     */
    private SnapshotStore<Long, ItemSnapshot> itemSnapshotStore;

    /** 物品仓储（读快照与发放共用同一份缓存）。 */
    private SnapshotItemStore itemStore;

    /** 两个追加日志（命令记录、流水）；关服时在排空之后关闭它们的 outbox。 */
    private java.util.List<AppendOnlyJournal<?>> itemJournals = java.util.List.of();

    /** 两个 outbox（命令记录、流水）；关服时关闭。 */
    private java.util.List<Outbox<?>> itemOutboxes = java.util.List.of();

    /** 定时刷库任务；关闭时先取消、再排空、最后关池。 */
    private Future<?> itemFlushJob;

    /**
     * 看门狗任务句柄（<b>只读状态、只打日志，不刷库</b>）。
     *
     * <p>为什么必须是另一条任务：调度用 {@code WithFixedDelay}（上一轮结束后才排下一轮），
     * 所以一次刷库卡住就等于整条刷库任务停了；而「积压告警」本身也在那一轮里 —— 卡住时它同样不会报。
     * 看门狗不刷库，所以不会被同一个卡住。
     */
    private Future<?> flushWatchdogJob;

    /**
     * 刷库节奏的<b>调度节拍</b>（毫秒）：与 {@code FlushRegistry.TICK_MS} 同一个数。
     *
     * <p><b>为什么不是各模块的间隔</b>：间隔是可热改的运营参数（{@code <模块>.flushIntervalMs}），
     * 而调度器注册时只能给一个固定 {@code period}。把间隔写进注册参数，改值就得
     * 「取消任务 + 重新注册」—— 那是有状态动作（漏了取消就是两个任务同时在刷）。
     * 所以这里固定一个节拍，每轮由 {@code FlushRegistry} 判断各模块「要不要真的刷」。
     */
    private static final long FLUSH_TICK_MS = FlushRegistry.TICK_MS;

    /**
     * 关服排空的预算（毫秒）。
     *
     * <p>8 秒：够扛住「库重启中」这类几十秒以内的抖动的一部分，又不会把关服拖成分钟级。
     * 排空失败后还有落盘兜底（{@link FlushSpill}），所以这里不需要更长。
     */
    private static final long FLUSH_DRAIN_BUDGET_MS = 8_000L;

    /** 看门狗周期：5 秒（只读状态 + 最多每分钟一条 WARN，开销可忽略）。 */
    private static final long FLUSH_WATCHDOG_MS = 5_000L;

    /** 追加日志的内存队列容量（条）。 */
    private static final int JOURNAL_CAPACITY = 50_000;

    /** 追加日志每次批量写的行数。 */
    private static final int JOURNAL_BATCH = 500;

    /** outbox 单段上限（字节）。 */
    private static final long OUTBOX_SEGMENT_BYTES = 4L * 1024 * 1024;

    /** outbox 全部段的上限（字节）；到顶后队列满会显式失败（不允许静默丢）。 */
    private static final long OUTBOX_MAX_BYTES = 512L * 1024 * 1024;

    /**
     * 归属快照的刷新间隔（毫秒）。
     *
     * <p>2 秒：切主靠「旧主看到 DRAINING → 排空 → 上报 FLUSHED」这条链，刷新间隔直接决定
     * 切换延迟；资源库这张表只有几十行，2 秒一条查询的代价可忽略。P1b 之前是 30 秒，
     * 那是纯静态来源时的保守值；接租约后必须调小，否则运维点了切主要等半分钟。
     */
    private static final long PLACEMENT_REFRESH_INTERVAL_MS = 2_000L;

    /** 刷库注册表（启动期装、关闭期拆；状态经 {@link FlushRuntime} 对外）。 */
    private FlushRegistry flushRegistry;

    /** 上一次「刷库卡住」告警的时刻（epoch 毫秒）；用于每分钟最多一条。 */
    private volatile long lastFlushStalledWarnMs;

    public EngineRuntimeExtension(int id) {
        super(id);
    }

    @Override
    public void setServerContext(ServerContext server) {
        this.serverContext = server;
        if (server instanceof GameServerEngine) {
            this.engine = (GameServerEngine) server;
        }
        super.setServerContext(server);
    }

    @Override
    public void init() {
        if (serverContext == null || engine == null) {
            // 明确失败而不是「少装一个端口继续跑」：少装端口的现象是登录回包发不出去、
            // 而日志里一切正常，比启动期失败难查得多。
            throw new IllegalStateException(
                    "<EngineRuntimeExtension> 未拿到引擎上下文，无法安装会话/回包/串行化端口");
        }
        UserRuntime.install(serverContext, engine);
        // 写模式声明必须先于任何仓储构造：仓储的构造期自检（WriteModeGuard）按它判断。
        PlatformWriteModes.ensureRegistered();
        EngineLogger.defaultLog.info("<EngineRuntimeExtension> user 端口已安装，登录走会话 lane（LocalRegisterDriver）");
        engine.getExtensionManager().addListeners(new UserCommandListeners(serverContext));
        // 客户端配置握手（cmd 90_1_0）：热更链路第 3 步的服务端侧。注册在 user 之后、战区之前 ——
        // 它只读配置缓存，不依赖任何业务模块；漏注册的表现是客户端发握手收不到回包（而不是报错）。
        engine.getExtensionManager().addListeners(new ConfigHandshakeListeners(serverContext));
        // 玩家邮箱（cmd 90_2_*）：三条命令总要注册 —— 邮箱不可用时要回 status=mailDisabled，
        // 而不是让引擎报「cmd 映射不存在」（那看起来像配置错误，实际只是没配库）。
        engine.getExtensionManager().addListeners(new MailListeners(serverContext));
        startWarZoneModule();
        startCrossServerGateway();
        startCrossServerRouterGateway();
        startPlacement();
        // 物品装配暂留本类（Phase D 迁走）：PeerExtension 在本类之后 init，登记物品操作时它已就绪。
        startItemStore();
    }

    @Override
    public void destroy() {
        // 互调入站已由 PeerExtension 按 yaml 逆序先关闭；这里继续拆物品写路径，
        // 再停跨服（不再发请求）、停战区（停刷新），最后拆 user 模块。
        stopItemRuntime();
        stopPlacement();
        stopCrossServerRouterGateway();
        stopCrossServerGateway();
        stopWarZoneModule();
        UserRuntime.destroy();
    }

    /** 会话关闭：交给 {@code UserRuntime}；登录侧的状态清理见 {@code AbstractLoginRegistrar#doCloseIOSession}。 */
    @Subscribe
    public void onSessionClose(SessionCloseEvent event) {
        UserRuntime.onSessionClose(event.session, event.reason);
    }

    /** 战区模块；{@code null} = 未配置或启动失败。业务侧用它读本地快照。 */
    public WarZoneGameModule warZoneModule() {
        return warZoneModule;
    }

    /** 跨服网关；{@code null} = 未配置或启动失败。业务侧用它发跨服请求。 */
    public CrossServerGateway crossServerGateway() {
        return crossServerGateway;
    }

    private void startWarZoneModule() {
        try {
            WarZoneGameModule module = WarZoneGameModule.startIfConfigured(new EngineLogSink()).orElse(null);
            if (module == null) {
                return;
            }
            try {
                WarZoneRuntime.install(module);
            } catch (RuntimeException e) {
                // 登记失败（进程里已经有一个）：把刚起的这个关掉，否则两个模块各自刷新。
                module.close();
                throw e;
            }
            warZoneModule = module;
        } catch (RuntimeException e) {
            warZoneModule = null;
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 战区模块启动失败，本进程不提供战区（登录不受影响）：{}",
                    e.getMessage(), e);
        }
    }

    private void stopWarZoneModule() {
        WarZoneGameModule current = warZoneModule;
        warZoneModule = null;
        if (current == null) {
            return;
        }
        // 先注销再关闭：关的过程中管理命令应该看到「未启用」，而不是撞上一个正在关的客户端。
        WarZoneRuntime.uninstall(current);
        try {
            current.close();
        } catch (RuntimeException e) {
            // 关服路径上不能因为战区抛异常打断后面的回收。
            EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 关闭战区模块时出错（继续关闭其它模块）：{}",
                    e.getMessage(), e);
        }
    }

    private void startCrossServerRouterGateway() {
        try {
            CrossServerRouterGateway gateway = CrossServerRouterGateway.startIfConfigured(new EngineLogSink())
                    .orElse(null);
            if (gateway == null) {
                return;
            }
            try {
                CrossServerRouterRuntime.install(gateway);
            } catch (RuntimeException e) {
                gateway.close();
                throw e;
            }
            crossServerRouterGateway = gateway;
        } catch (RuntimeException e) {
            crossServerRouterGateway = null;
            // 配了却起不来是不是致命：与旧网关同口径 —— 记 ERROR，登录与战区不受影响。
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 多路跨服网关启动失败，业务只能走旧的单路网关"
                    + "（若也没配则跨服调用不可用）：{}", e.getMessage(), e);
        }
    }

    private void stopCrossServerRouterGateway() {
        CrossServerRouterGateway current = crossServerRouterGateway;
        crossServerRouterGateway = null;
        if (current == null) {
            return;
        }
        // 先注销再关闭：关的过程中业务不该拿到一个正在关的网关。
        CrossServerRouterRuntime.uninstall(current);
        try {
            current.close();
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 关闭多路跨服网关时出错（继续关闭其它模块）：{}",
                    e.getMessage(), e);
        }
    }

    private void startCrossServerGateway() {
        try {
            CrossServerGateway gateway = CrossServerGateway.startIfConfigured(new EngineLogSink()).orElse(null);
            if (gateway == null) {
                return;
            }
            try {
                CrossServerRuntime.install(gateway);
            } catch (RuntimeException e) {
                // 登记失败（同一用途已经有一个）：把刚建的关掉，否则两条通道各发一份请求，
                // 而调用方只看得到其中一条的结论。
                gateway.close();
                throw e;
            }
            crossServerGateway = gateway;
        } catch (RuntimeException e) {
            crossServerGateway = null;
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 跨服网关启动失败，本进程不提供跨服调用"
                    + "（登录与战区不受影响）：{}", e.getMessage(), e);
        }
    }

    private void stopCrossServerGateway() {
        CrossServerGateway current = crossServerGateway;
        crossServerGateway = null;
        if (current == null) {
            return;
        }
        // 先注销再关闭：关的过程中业务不该还从这里拿到一个正在关的网关。
        CrossServerRuntime.uninstall(current);
        try {
            current.close();
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 关闭跨服网关时出错（继续关闭其它模块）：{}",
                    e.getMessage(), e);
        }
    }

    /**
     * 装归属快照（P0 只读）：静态来源 + 周期刷新。
     *
     * <p><b>为什么失败不阻止启动</b>：P0 不改行为；归属读不到时路由回落到静态
     * {@code ZoneUnit.NodeId}，与接入前完全一致。失败要可见（ERROR），但不能让一次
     * 资源库抖动把整个进程挡在门外。
     *
     * <p><b>为什么先于 {@code PeerExtension}</b>：按用户投递的路由在
     * {@code PeerExtension#installUserCall} 里构造，它通过 {@link PlacementRuntime#current()}
     * 拿归属快照的提供者。晚装会让第一次路由走静态口径，而日志里看不出是「还没装」还是「没有该单元」。
     */
    private void startPlacement() {
        int localNodeId = NodeIdConfig.configured().orElse(0);
        // 资源库是本进程的基础设施（区服拓扑、归属、业务配置都从它来）：连不上就起不来，
        // 不能带着一个「归属靠猜」的进程继续跑。异常故意放在 try 之外，不被下面的回退吞掉。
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
            EngineLogger.defaultLog.info("<EngineRuntimeExtension> 归属快照已启动：source={} localNodeId={} "
                            + "refreshMs={}（按合服单元归属，不按用户；无租约行时回落 ZoneUnit.NodeId；"
                            + "管理命令 placement_info 可查）",
                    source.name(), localNodeId, PLACEMENT_REFRESH_INTERVAL_MS);
        } catch (RuntimeException e) {
            if (runtime != null) {
                runtime.stop();
            }
            if (installed) {
                PlacementRuntime.uninstall();
            }
            placementRuntime = null;
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 归属快照启动失败，路由回落到静态 NodeId"
                    + "（行为与接入前一致）：{}", e.getMessage(), e);
        }
    }

    /**
     * 资源库连接。<b>连不上就是启动失败</b>：区服拓扑、归属、业务配置都依赖它，
     * 带着静态回退继续跑只会把「库挂了」伪装成「一切正常」。
     */
    private Db resourceDb() {
        try {
            return DbManager.getInstance().getDb(DbNames.RESOURCE);
        } catch (RuntimeException e) {
            throw new IllegalStateException("<EngineRuntimeExtension> 资源库连接不可用，进程无法启动："
                    + e.getMessage(), e);
        }
    }

    /**
     * 归属来源：优先「{@code ZoneUnit.NodeId} + {@code game_unit_lease}」，
     * 资源库不可用时退回纯静态。
     *
     * <p>表不存在不算失败：{@link LeaseAwarePlacementSource} 会回落到静态归属并打一条 INFO，
     * 所以可以先上线再建表/写行。资源库连接本身不可用才退回 {@link StaticPlacementSource}。
     */
    private PlacementSource placementSource(Db resourceDb) {
        if (resourceDb == null) {
            return new StaticPlacementSource(ZoneService.instance::getTopologySnapshot, System::currentTimeMillis);
        }
        return new LeaseAwarePlacementSource(ZoneService.instance::getTopologySnapshot, resourceDb,
                System::currentTimeMillis);
    }

    /**
     * 装排空协调器：DRAINING → 踢人/等走完/刷库/上报 FLUSHED；FENCED → 踢人但不刷库。
     *
     * <p><b>为什么踢人而不是直接调保存</b>：正常下线链（会话关闭 → 登出事件 → 保存）是唯一
     * 被完整测过的保存路径；绕过它会漏掉在线记录、审计与对象回收。
     *
     * <p><b>刷库失败/超时都不上报 FLUSHED</b>：上报等于告诉控制面「可以切了」；旧主还有活会话
     * 或数据没落库时切走，就是两个进程同时写同一个用户。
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
                        // 迁移踢人必须让对象不可复用：新主会重新加载，旧对象不能进离线缓存。
                        UserService.instance.kickOutUser4Amdin(userId, prompt);
                    }
                }
            };
        };
        DrainCoordinator.FlushAction flush = () -> {
            FlushRuntime.registry().ifPresent(registry -> {
                FlushRegistry.DrainResult result = registry.drainOnShutdown(FLUSH_DRAIN_BUDGET_MS);
                if (!result.clean()) {
                    throw new IllegalStateException("刷库未干净：remaining=" + result.remaining()
                            + " attempts=" + result.attempts() + " lastError=" + result.lastError());
                }
            });
            // 在线记录/在线秒数也走现有排空（用户已被踢下线，这里通常是空操作）。
            UserService.instance.drainOnlineUsersForShutdown(FLUSH_DRAIN_BUDGET_MS);
        };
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
                unitId -> com.zyd.game.gameserver.zone.ZoneService.instance.handoverUnit(unitId));
        drainCoordinator = coordinator;
        drainScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "<drain-coordinator>");
            thread.setDaemon(true);
            return thread;
        });
        drainFuture = drainScheduler.scheduleWithFixedDelay(() -> tickDrain(coordinator),
                1L, 1L, TimeUnit.SECONDS);
        EngineLogger.defaultLog.info("<EngineRuntimeExtension> 排空协调器已启动：1 秒一轮，"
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
                    // 归属集合变了：新主要尽快加载、旧主要尽快卸载，不能等 60 秒热更。
                    ZoneService.instance.reloadZonesNow();
                } catch (RuntimeException e) {
                    EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 归属变化后重载区服失败"
                            + "（下一轮热更会重试）：{}", e.getMessage());
                }
            }
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.error("<DrainCoordinator> tick 失败（下一轮重试）：{}", e.getMessage(), e);
        }
    }

    private void stopPlacement() {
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
        PlacementRuntime current = placementRuntime;
        placementRuntime = null;
        PlacementRuntime.uninstall();
        if (current != null) {
            current.stop();
        }
    }

    /**
     * 装配物品库：余额快照 / 追加日志 / 写服务 / write-behind 刷库。
     *
     * <p><b>失败方向是「物品操作明确不可用」，不是启动失败</b>：物品库配置坏了只影响物品链路
     * （快照查询回 {@code ITEM_STORE_NOT_CONFIGURED}、写操作不登记），踢人 / 登录 / 跨服不受影响。
     *
     * <p>本方法暂留组合根，Phase D 整体迁入物品模块的 Extension；互调操作登记已由
     * {@code PeerExtension} 负责，它在本类之后 init，因此能读到这里装好的 {@link UserItemRuntime}。
     */
    private void startItemStore() {
        try {
            // 传区服拓扑来源：zone-prefix 模式下玩家资产表按玩家 id 的区号前缀落 user_z<originZoneId>。
            // 用方法引用而不是先取一张表：路由表随热更整份替换，缓存住就会「新区玩家查不到库」。
            itemStoreConfig = ItemStoreConfig.loadConfigured(
                    com.zyd.game.gameserver.zone.ZoneService.instance::getUserDbRouteTable).orElse(null);
        } catch (RuntimeException e) {
            itemStoreConfig = null;
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 物品库配置无效，本进程的物品快照查询"
                    + "会明确回 ITEM_STORE_NOT_CONFIGURED（踢人、登录与跨服不受影响）：{}", e.getMessage(), e);
        }
        // 写服务的装配与「读快照」同源：都依赖物品库。但写还需要物品定义（JSONL 配置），
        // 所以「可用性」是一个运行期问题，交给 UserItemRuntime 如实报告。
        if (itemStoreConfig != null) {
            // 余额 / 命令记录 / 审计流水共用一个连接池（两个池会让「余额成功、记录失败」的窗口变大）。
            // 余额 / 流水 / 命令记录走同一个路由（分片模式下三者按同一个 userId 落到同一个 user_zN 库）。
            // 每张表各自一个路由实例：目标标识里带表名，共用会把流水聚到「物品」那个键上。
            SnapshotStore<Long, ItemSnapshot> snapshots =
                    new SnapshotStore<>("user_item", itemStoreConfig.snapshotSource());
            SnapshotItemStore store = new SnapshotItemStore(snapshots);

            // 追加日志：命令记录与流水各自一条队列 + 一个 outbox（队列满时落本地文件，库恢复后自动回放）。
            Outbox<CommandRow> commandOutbox = newItemOutbox("command", CommandRow.CODEC);
            Outbox<LedgerRow> ledgerOutbox = newItemOutbox("ledger", LedgerRow.CODEC);
            AppendOnlyJournal<CommandRow> commandJournal = new AppendOnlyJournal<>(
                    "user_item_command",
                    new CommandJournalSink(itemStoreConfig.routerFor("user_item_command")),
                    CommandRow.CODEC, JOURNAL_CAPACITY, JOURNAL_BATCH, commandOutbox);
            AppendOnlyJournal<LedgerRow> ledgerJournal = new AppendOnlyJournal<>(
                    "user_item_ledger",
                    new LedgerJournalSink(itemStoreConfig.routerFor("user_item_ledger")),
                    LedgerRow.CODEC, JOURNAL_CAPACITY, JOURNAL_BATCH, ledgerOutbox);

            itemSnapshotStore = snapshots;
            itemStore = store;
            itemJournals = java.util.List.of(commandJournal, ledgerJournal);
            itemOutboxes = java.util.List.of(commandOutbox, ledgerOutbox);

            // 溢出转邮件的投递口：**每次写时解析** MailboxRuntime（邮箱在 MailboxExtension 才装）。
            // 先绑一个引用会把「谁先初始化」变成隐性前置条件 —— 与离线发放、user.mail.deliver 同一做法。
            JournalItemCommandRecordStore commandStore = new JournalItemCommandRecordStore(
                    commandJournal, new JdbcItemCommandRecordStore(
                            itemStoreConfig.routerFor("user_item_command")));
            UserItemService itemService = new UserItemService(JsonlItemCatalog.INSTANCE, store,
                    new JournalItemAuditStore(ledgerJournal), commandStore,
                    () -> MailboxRuntime.service().map(mailbox -> mailbox::deliver));
            UserItemExchangeService exchangeService = new UserItemExchangeService(
                    JsonlItemCatalog.INSTANCE, itemService, commandStore);
            UserItemRuntime.install(itemService, exchangeService, store);
            // 刷库节奏：读运营参数 item.flushIntervalMs（未启用参数库 = 空快照 = 默认 1 秒）。
            // 每轮重新读快照，所以改值后最多等一次参数刷新（30 秒）或 reload_config 就生效。
            // 注册表是通用的（misc.writebehind）：以后邮件、统计等模块各自实现一个 FlushTarget 即可。
            //
            // 唯一注册点：本方法是注册周期任务的唯一地方，且注册前先拒绝「已经有了」——
            // 一份写缓存被两条周期任务驱动不会报错、不会写坏数据，只会让间隔参数失去意义、
            // 失败计数翻倍、监控出现两条曲线（详见 FlushRegistry 的 duplicateTickDetection）。
            if (flushRegistry != null) {
                throw new IllegalStateException("<EngineRuntimeExtension> write-behind 已经装配过："
                        + "重复装配会让同一份写缓存被两条周期任务驱动");
            }
            // 顺序：余额快照 → 命令记录 → 流水（命令记录早于余额会让重试少发）。
            flushRegistry = new FlushRegistry(new GameParamsFlushSource())
                    .register(new ItemFlushTarget(snapshots, commandJournal, ledgerJournal))
                    // 打开「第二个驱动者」自检：真实 tick 间隔明显小于节拍就 WARN。
                    .enableDuplicateTickDetection();
            FlushRuntime.install(flushRegistry);
            itemFlushJob = SchedulerManager.Schedulor.register(new JobContext(this::flushTick,
                    ScheduleType.WithFixedDelay, FLUSH_TICK_MS, FLUSH_TICK_MS,
                    TimeUnit.MILLISECONDS));
            // 看门狗：低频、只读状态。它存在的唯一理由是「刷库卡住时没人会喊」——
            // 而它不能是刷库任务自己（卡住的那个正是它）。
            flushWatchdogJob = SchedulerManager.Schedulor.register(new JobContext(this::flushWatchdog,
                    ScheduleType.WithFixedDelay, FLUSH_WATCHDOG_MS, FLUSH_WATCHDOG_MS,
                    TimeUnit.MILLISECONDS));
            EngineLogger.defaultLog.info("<EngineRuntimeExtension> write-behind 已启用：节拍 {}ms、"
                            + "模块 {}（刷库间隔是运营参数 <模块>.{}，可热改；"
                            + "GM 发放与游戏内写入走同一个节奏）",
                    FLUSH_TICK_MS, flushRegistry.names(), FlushRegistry.INTERVAL_KEY);
            replayFlushSpill();
        }
        UserItemRuntime.unavailableReason().ifPresentOrElse(
                reason -> EngineLogger.defaultLog.info(
                        "<EngineRuntimeExtension> 物品写服务不可用：{}", reason),
                () -> EngineLogger.defaultLog.info("<EngineRuntimeExtension> 物品写服务已装配"
                        + "（物品库 + 物品定义都在）"));
    }

    /**
     * 调度节拍：让注册表判断各模块该不该刷。
     *
     * <p><b>异常只记日志，不能让调度线程死掉</b> —— 注册表内部已经按模块吞掉了刷库异常，
     * 这里兜的是「连判断都出错」这种不该发生的情况（例如参数来源实现有 bug）。
     */
    private void flushTick() {
        FlushRegistry registry = flushRegistry;
        if (registry == null) {
            return;
        }
        try {
            registry.tick();
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<EngineRuntimeExtension> write-behind 节拍出错（下一轮继续）：{}",
                    e.getMessage(), e);
        } finally {
            // 通知（含积压告警、失败、恢复）由这里统一打日志：公共层不绑定日志实现。
            FlushRuntime.logNotices();
        }
    }

    /**
     * 启动补写：上一次关服没刷进库、落盘兜底的内容。
     *
     * <p><b>为什么在装配之后立刻做</b>：这些条目属于玩家资产，越早回到库里越好；
     * 而且它们必须先于任何新写入进入缓存（否则新写入会与补写内容抢同一个 (用户, 物品) 的增量合并顺序，
     * 结果仍然正确，但排查时对不上）。
     *
     * <p><b>失败只记日志，不阻止启动</b>：兜底文件保留着，下次还能补 ——
     * 让进程起不来会把「数据没补上」升级成「服务不可用」。
     */
    private void replayFlushSpill() {
        FlushRegistry registry = flushRegistry;
        if (registry == null) {
            return;
        }
        try {
            FlushSpill.ReplayResult result = FlushSpill.replay(flushSpillFile(), registry);
            if (result.restored() == 0 && result.unknown().isEmpty() && result.failed().isEmpty()) {
                return;
            }
            if (result.deleted()) {
                EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 已补写上轮关服未落库的 {} 条"
                        + "（兜底文件已删除）：{}", result.restored(), result.detail());
            } else {
                EngineLogger.defaultLog.error("<EngineRuntimeExtension> 关服兜底补写未完成"
                                + "（放回 {} 条，未知模块 {}，失败模块 {}）：{} —— 文件保留，"
                                + "库恢复后重启即可再补；处理完前不要手工删它",
                        result.restored(), result.unknown(), result.failed(), result.detail());
            }
        } catch (RuntimeException | java.io.IOException e) {
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 关服兜底文件读取失败（保留原文件）：{}",
                    e.getMessage(), e);
        }
    }

    /** 兜底文件：工作目录下的固定名字（与「这个进程的那套库」绑定）。 */
    private static java.nio.file.Path flushSpillFile() {
        return java.nio.file.Path.of("item-flush-spill.jsonl");
    }

    /**
     * outbox 目录：默认工作目录下的 {@code item-outbox}，可用 {@code -Dcom.zyd.game.itemOutboxDir}
     * 覆盖。
     *
     * <p><b>必须放在本地持久卷</b>：它是「库不可用时也不丢审计行」的最后一级缓冲；
     * 容器重建会丢它，NFS 上多节点共享 append 不可靠。
     */
    private static java.nio.file.Path itemOutboxDirectory() {
        String configured = System.getProperty("com.zyd.game.itemOutboxDir");
        return configured == null || configured.isBlank()
                ? java.nio.file.Path.of("item-outbox")
                : java.nio.file.Path.of(configured.trim());
    }

    private static <T> Outbox<T> newItemOutbox(String name, JournalCodec<T> codec) {
        return new Outbox<>(itemOutboxDirectory().resolve(name), name, codec,
                OUTBOX_SEGMENT_BYTES, OUTBOX_MAX_BYTES);
    }

    /**
     * 关服排空：停调度 → 带重试地刷 → 还不行就落盘兜底。
     *
     * <p><b>为什么不是「刷一次、失败记个 WARN」</b>：写缓存里是玩家资产，关服时一次瞬时失败就丢一批；
     * 而重试的代价只是关服慢几百毫秒。预算用完仍失败才落盘 —— 落盘不要求库可用，只要求磁盘可写。
     */
    private void drainFlushOnShutdown() {
        Future<?> flushJob = itemFlushJob;
        itemFlushJob = null;
        if (flushJob != null) {
            flushJob.cancel(false);
        }
        Future<?> watchdogJob = flushWatchdogJob;
        flushWatchdogJob = null;
        if (watchdogJob != null) {
            watchdogJob.cancel(false);
        }
        FlushRegistry registry = flushRegistry;
        flushRegistry = null;
        FlushRuntime.uninstall();
        if (registry == null) {
            return;
        }
        FlushRegistry.DrainResult result = registry.drainOnShutdown(FLUSH_DRAIN_BUDGET_MS);
        if (result.clean()) {
            EngineLogger.defaultLog.info("<EngineRuntimeExtension> 关服排空完成：{} 轮，全部已落库",
                    result.attempts());
            return;
        }
        // 排空失败：先落盘，再报错。顺序不能反 —— 报错之后如果进程被运维立刻杀掉，就没机会落盘了。
        int spilled = 0;
        String spillError = "";
        try {
            spilled = FlushSpill.write(flushSpillFile(), registry);
        } catch (RuntimeException | java.io.IOException e) {
            spillError = "；落盘也失败：" + e.getMessage();
        }
        if (spilled > 0) {
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 关服排空失败（{} 轮后仍有 {} 条未落库：{}），"
                            + "已落盘 {} 条到 {}（下次启动自动补写）{}",
                    result.attempts(), result.remaining(), result.lastError(), spilled,
                    flushSpillFile().toAbsolutePath().normalize(), spillError);
        } else {
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 关服排空失败（{} 轮后仍有 {} 条未落库：{}），"
                            + "且落盘未成功 —— 这些变更会丢，请人工核对{}",
                    result.attempts(), result.remaining(), result.lastError(), spillError);
        }
    }

    /**
     * 看门狗：只读状态。刷库这一轮卡住时喊一声（每分钟最多一条）。
     *
     * <p><b>为什么不在这里重试刷库</b>：重试会与卡住的那一轮并发（虽然写缓存有锁，但那等于
     * 让两条路径抢同一把锁、把问题藏起来）。这里只负责「让人知道」—— 处置是运维的事
     * （查库、或重启进程；数据在内存里，重启会丢，所以重启前先看兜底文件是否有内容）。
     */
    private void flushWatchdog() {
        FlushRegistry registry = flushRegistry;
        if (registry == null) {
            return;
        }
        registry.stalled().ifPresent(message -> {
            long now = System.currentTimeMillis();
            if (now - lastFlushStalledWarnMs < 60_000L) {
                return;
            }
            lastFlushStalledWarnMs = now;
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> {}", message);
        });
        FlushRuntime.logNotices();
    }

    /** 拆物品写路径：先停调度、排空 / 兜底落盘，再关 outbox 与连接池。Phase D 迁入物品 Extension。 */
    private void stopItemRuntime() {
        UserItemRuntime.uninstall();
        // 物品写路径：先停调度、带重试地排空，还不行就落盘兜底（见 drainFlushOnShutdown）。
        drainFlushOnShutdown();
        SnapshotStore<Long, ItemSnapshot> snapshots = itemSnapshotStore;
        itemSnapshotStore = null;
        itemStore = null;
        if (snapshots != null && snapshots.pendingCount() > 0) {
            EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 排空之后物品快照仍有 {} 个用户待落库"
                    + "（已由兜底文件覆盖；若落盘也失败，这些变更会丢）", snapshots.pendingCount());
        }
        java.util.List<AppendOnlyJournal<?>> journals = itemJournals;
        itemJournals = java.util.List.of();
        for (AppendOnlyJournal<?> journal : journals) {
            if (journal.pendingCount() > 0) {
                EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 排空之后日志「{}」仍有 {} 条待落库"
                                + "（内存部分已由兜底文件覆盖；outbox 段保留在 {}）",
                        journal.table(), journal.pendingCount(),
                        itemOutboxDirectory().toAbsolutePath().normalize());
            }
        }
        java.util.List<Outbox<?>> outboxes = itemOutboxes;
        itemOutboxes = java.util.List.of();
        for (Outbox<?> outbox : outboxes) {
            try {
                outbox.close();
            } catch (RuntimeException e) {
                EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 关闭物品 outbox 时出错（继续关闭）：{}",
                        e.getMessage(), e);
            }
        }
        // 物品库的池在这里关：入站互调服务已由 PeerExtension 先停，不会有新调用打到正在关的池。
        ItemStoreConfig items = itemStoreConfig;
        itemStoreConfig = null;
        if (items != null) {
            try {
                items.close();
            } catch (RuntimeException e) {
                EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 关闭物品库连接池时出错（继续关闭互调服务）：{}",
                        e.getMessage(), e);
            }
        }
    }
}
