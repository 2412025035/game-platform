package com.zyd.game.gameserver.runtime;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.event.Subscribe;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.SessionCloseEvent;
import com.zyd.game.gameserver.config.ConfigCaches;
import com.zyd.game.gameserver.config.ConfigFingerprint;
import com.zyd.game.gameserver.config.tables.ConfigTablesRuntime;
import com.zyd.game.gameserver.crossserver.CrossServerGateway;
import com.zyd.game.gameserver.crossserver.CrossServerRuntime;
import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.crossserver.CrossServerRouterGateway;
import com.zyd.game.gameserver.crossserver.CrossServerRouterRuntime;
import com.zyd.game.gameserver.module.activity.ConfigHandshakeListeners;
import com.zyd.game.gameserver.module.activity.config.ActivityConfigCaches;
import com.zyd.game.gameserver.module.activity.config.GameParamDb;
import com.zyd.game.gameserver.module.item.JsonlItemCatalog;
import com.zyd.game.gameserver.peer.PeerKickOutOperation;
import com.zyd.game.gameserver.peer.PeerMailDeliverOperation;
import com.zyd.game.gameserver.peer.PeerReloadOperation;
import com.zyd.game.gameserver.peer.PeerService;
import com.zyd.game.gameserver.peer.ReloadBroadcast;
import com.zyd.game.gameserver.peer.ReloadBroadcastConfig;
import com.zyd.game.gameserver.peer.ReloadBroadcastRuntime;
import com.zyd.game.gameserver.peer.UserCallConfig;
import com.zyd.game.gameserver.peer.UserCallDispatcher;
import com.zyd.game.gameserver.peer.UserCallRouter;
import com.zyd.game.gameserver.peer.UserCallRuntime;
import com.zyd.game.gameserver.peer.ZoneUserCallRouter;
import com.zyd.game.gameserver.scheduler.JobContext;
import com.zyd.game.gameserver.scheduler.ScheduleType;
import com.zyd.game.gameserver.scheduler.SchedulerManager;
import com.zyd.game.gameserver.user.UserCommandListeners;
import com.zyd.game.gameserver.user.UserRuntime;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.user.account.PeerAccountResolveOperation;
import com.zyd.game.gameserver.user.account.PeerAuthIdCardOperation;
import com.zyd.game.gameserver.user.item.CommandJournalSink;
import com.zyd.game.gameserver.user.item.CommandRow;
import com.zyd.game.gameserver.user.item.ItemFlushTarget;
import com.zyd.game.gameserver.user.item.ItemSnapshot;
import com.zyd.game.gameserver.observation.ActorPermitExpansionLogConfig;
import com.zyd.game.gameserver.user.item.ItemStoreConfig;
import com.zyd.game.gameserver.user.item.JdbcItemCommandRecordStore;
import com.zyd.game.gameserver.user.item.JournalItemAuditStore;
import com.zyd.game.gameserver.user.item.JournalItemCommandRecordStore;
import com.zyd.game.gameserver.user.item.LedgerJournalSink;
import com.zyd.game.gameserver.user.item.LedgerRow;
import com.zyd.game.gameserver.user.item.PeerItemExchangeOperation;
import com.zyd.game.gameserver.user.item.PeerItemGrantOperation;
import com.zyd.game.gameserver.user.item.PeerItemSnapshotOperation;
import com.zyd.game.gameserver.user.item.SnapshotItemStore;
import com.zyd.game.gameserver.user.item.UserItemExchangeService;
import com.zyd.game.gameserver.user.item.UserItemRuntime;
import com.zyd.game.gameserver.user.item.UserItemService;
import com.zyd.game.gameserver.user.mail.MailListeners;
import com.zyd.game.gameserver.user.mail.MailStoreConfig;
import com.zyd.game.gameserver.user.mail.MailboxRuntime;
import com.zyd.game.gameserver.user.mail.MailboxService;
import com.zyd.game.gameserver.user.login.PeerUserResolveOperation;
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
import com.zyd.game.gameserver.zone.placement.PlacementSnapshot;
import com.zyd.game.gameserver.zone.placement.PlacementSource;
import com.zyd.game.gameserver.zone.placement.PlacementStats;
import com.zyd.game.gameserver.zone.placement.StaticPlacementSource;
import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.append.AppendOnlyJournal;
import com.zyd.game.misc.storage.append.JournalCodec;
import com.zyd.game.misc.storage.append.Outbox;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;
import com.zyd.game.misc.writebehind.FlushRegistry;
import com.zyd.game.misc.writebehind.FlushSpill;
import com.zyd.game.rpc.peer.PeerCallRejectedException;

import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * <b>自有引擎上的进程级组合根</b>：装 user 端口与命令、起战区模块、跨服网关与互调服务端，
 * 关服时逆序拆掉。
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
 *   <li><b>起互调服务端</b>（{@link PeerService}）：把业务登记的操作挂到端口上，让跨服 / GM 能调进来。
 *       它<b>排在网关之后</b>：入站处理器常常要用出站网关（例如 GM 让游戏服去跨服查数据）。</li>
 * </ol>
 *
 * <p><b>为什么这三个可选模块「失败只记 ERROR、不打断启动」</b>：本扩展的 {@code init()} 一旦抛异常，
 * 引擎会记 {@code extension init error} 并<b>继续</b>启动 —— 而 user 端口与初始化此时已经做完。
 * 也就是说「抛」既不能让进程起不来，又会让人以为问题在 user 模块。所以显式 catch 并记 ERROR：
 * 登录不受影响，日志里能一眼看到是哪个模块没起来。
 *
 * <p><b>启动顺序与关闭顺序相反</b>：user → 战区 → 跨服 → 互调服务端；
 * 关闭是 互调服务端 → 跨服 → 战区 → user。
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
     * 互调服务端（入站方向）；{@code null} = 未配置（{@code -Dcom.zyd.game.peer.serviceConfigPath} 没设）
     * 或启动失败（已记 ERROR）。
     */
    private PeerService peerService;

    /**
     * 合服单元归属快照（P0 只读）；{@code null} = 没起来（区服还没加载完等）。
     *
     * <p>它先于 {@link #startPeerService()} 安装：按用户投递的路由要读它。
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

    /**
     * 邮箱库连接（{@code null} = 未配置，或配了但物品写服务不可用）。
     *
     * <p>与 {@link #itemStoreConfig} 分开两个池：邮件在玩家分片（{@code user_z<originZoneId>}）、
         * 物品也在玩家分片但走另一套路由与刷库节奏，混用会让「玩家点领取」同时压物品写与邮件读
         * （见 {@link MailStoreConfig}）。
     * 关闭时在 {@link #destroy()} 里释放。
     */
    private MailStoreConfig mailStoreConfig;

    /**
     * 额度扩容落库（{@code null} = 未配置或启动失败）；与监听器、连接池同生命周期。
     */
    private ActorPermitExpansionLogConfig permitExpansionLogConfig;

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
        startPeerService();
        // 邮箱服务必须在 startPeerService 之后装：它捕获的是那里装好的 UserItemRuntime（领取要发物品）。
        startMailbox();
        // 额度扩容落库放最后：它只依赖 actor 的观测回调，不依赖其它任何运行时。
        startPermitExpansionLog();
    }

    @Override
    public void destroy() {
        // 严格逆序：先停入站（不再接新调用，避免在依赖拆掉之后还在处理请求）、再停跨服（不再发请求）、
        // 再停战区（停刷新）、最后拆 user 模块。
        // 扩容落库最先拆：它只写自己的池，越早停越不会在关服尾巴上产生「写不进去」的告警噪声。
        stopPermitExpansionLog();
        // 邮箱在 stopPeerService 之前拆：它捕获了 UserItemRuntime 里的物品写服务，
        // 反过来会让「拆到一半的邮箱」还能被一条在途领取调到。
        stopMailbox();
        stopPeerService();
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

    /** 互调服务端；{@code null} = 未配置或启动失败。业务侧一般不需要它（操作走 {@code PeerOperations}）。 */
    public PeerService peerService() {
        return peerService;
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
     * <p><b>为什么先于 {@link #startPeerService()}</b>：按用户投递的路由在
     * {@code installUserCall} 里构造，它要拿到归属快照的提供者。晚装会让第一次路由
     * 走静态口径，而日志里看不出是「还没装」还是「没有该单元」。
     */
    private void startPlacement() {
        int localNodeId = NodeIdConfig.configured().orElse(0);
        PlacementRuntime runtime = null;
        boolean installed = false;
        try {
            Db resourceDb = resourceDbOrNull();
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

    /** 资源库连接；不可用时返回 {@code null}（归属回落到静态，排空协调器不启动）。 */
    private Db resourceDbOrNull() {
        try {
            return DbManager.getInstance().getDb(DbNames.RESOURCE);
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 资源库连接不可用，归属快照使用静态来源"
                    + "（行为与接入前一致）：{}", e.getMessage());
            return null;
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

    private void startPeerService() {
        try {
            // 入站操作必须在 PeerService 启动**之前**登记：服务定义在启动时固定，
            // 之后登记不会生效，对端只会看到 UNSUPPORTED（见 PeerOperations#sealed）。
            registerReloadBroadcast();
            UserCallConfig userCallConfig = loadUserCallConfig();
            registerUserCallOperations(userCallConfig);
            registerUserItemOperation(userCallConfig);
            registerMailDeliverOperation();
            installUserCall(userCallConfig);
            peerService = PeerService.startIfConfigured(new EngineLogSink()).orElse(null);
        } catch (RuntimeException e) {
            peerService = null;
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 互调服务端启动失败，本进程不接受跨服 / GM 的"
                    + "互调调用（登录、战区与出站跨服不受影响）：{}", e.getMessage(), e);
        }
    }

    /**
     * 装邮箱（玩家侧：列表 / 标记已读 / 领取）。
     *
     * <p><b>失败方向是「回 mailDisabled」，不是启动失败</b>：邮箱只是玩家资产的一条入口，
     * 它起不来时登录、战区、跨服、GM 直发都还能用；让整个进程起不来是过度反应。
     * 但要把原因写进 {@link MailboxRuntime#markDisabled(String)} 并记 ERROR ——
     * 否则现象是「玩家点领取没反应」，而日志里只说「不可用」不说「缺什么」。
     *
     * <p><b>必须在 {@link #startPeerService()} 之后调用</b>：{@code UserItemRuntime} 在那里装，
     * 而领取要发物品，缺它装上的邮箱等于「能看不能领」。
     */
    private void startMailbox() {
        try {
            MailStoreConfig config = MailStoreConfig.loadConfigured(
                    com.zyd.game.gameserver.zone.ZoneService.instance::getUserDbRouteTable).orElse(null);
            if (config == null) {
                MailboxRuntime.markDisabled("未配置邮箱库（-D" + MailStoreConfig.CONFIG_PATH_PROPERTY + "）");
                EngineLogger.defaultLog.info("<EngineRuntimeExtension> 邮箱未启用：{}",
                        MailboxRuntime.unavailableReason().orElse(""));
                return;
            }
            UserItemService itemService = UserItemRuntime.service().orElse(null);
            SnapshotStore<Long, ItemSnapshot> snapshots = itemSnapshotStore;
            if (itemService == null || snapshots == null) {
                // 配了邮箱库却没有物品写服务：池白开一次就关掉，不留一个没人用的连接池。
                config.close();
                MailboxRuntime.markDisabled("物品写服务不可用（领取要发物品）："
                        + UserItemRuntime.unavailableReason().orElse("原因未知"));
                EngineLogger.defaultLog.info("<EngineRuntimeExtension> 邮箱未启用：{}",
                        MailboxRuntime.unavailableReason().orElse(""));
                return;
            }
            mailStoreConfig = config;
            // 领取的跨模式提交要「先刷余额快照、再标已领」：屏障就是快照的定向落库。
            MailboxRuntime.install(new MailboxService(config.store(), itemService,
                    snapshots::flushOwner));
            EngineLogger.defaultLog.info("<EngineRuntimeExtension> 邮箱已启用（玩家侧 cmd {} / {} / {}："
                            + "列表 / 标记已读 / 领取；GM 发信只写 user_mail，不碰库存）",
                    MailListeners.CMD_LIST, MailListeners.CMD_READ, MailListeners.CMD_CLAIM);
        } catch (RuntimeException e) {
            MailboxRuntime.markDisabled("邮箱启动失败：" + e.getMessage());
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 邮箱启动失败，玩家侧邮件命令会回 mailDisabled"
                    + "（登录、物品与 GM 直发不受影响）：{}", e.getMessage(), e);
        }
    }

    /** 拆邮箱：先让命令拿到「不可用」，再关池（顺序反了会让一条在途领取踩到已关闭的池）。 */
    private void stopMailbox() {
        MailboxRuntime.uninstall();
        MailStoreConfig config = mailStoreConfig;
        mailStoreConfig = null;
        if (config != null) {
            try {
                config.close();
            } catch (RuntimeException e) {
                EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 关闭邮箱库连接池时出错（继续关服）：{}",
                        e.getMessage(), e);
            }
        }
    }

    /**
     * 装「额度扩容落库」（actor 观测回调 → {@code platform_gm.actor_permit_expansion_log}）。
     *
     * <p><b>失败方向是「不落库」，不是启动失败</b>：它只影响 GM 能看到多少扩容记录，
     * 与游戏玩法无关；但要把原因记 ERROR —— 否则现象是「GM 里一条扩容都没有」，
     * 而日志里什么都不说。
     *
     * <p><b>默认不配就不装</b>：未设 {@code -Dcom.zyd.game.permitExpansionLogConfigPath} 时
     * 直接返回（本地开发不一定有 GM 库）。这与 {@link #startMailbox()} 的处理一致。
     */
    private void startPermitExpansionLog() {
        try {
            permitExpansionLogConfig = ActorPermitExpansionLogConfig.loadConfigured().orElse(null);
            if (permitExpansionLogConfig == null) {
                EngineLogger.defaultLog.info("<EngineRuntimeExtension> 扩容落库未启用（未配置 -D{}）",
                        ActorPermitExpansionLogConfig.CONFIG_PATH_PROPERTY);
            }
        } catch (RuntimeException e) {
            permitExpansionLogConfig = null;
            EngineLogger.defaultLog.error("<EngineRuntimeExtension> 扩容落库启动失败，GM 将看不到扩容记录"
                    + "（不影响调度与玩法）：{}", e.getMessage(), e);
        }
    }

    private void stopPermitExpansionLog() {
        ActorPermitExpansionLogConfig config = permitExpansionLogConfig;
        permitExpansionLogConfig = null;
        if (config == null) {
            return;
        }
        try {
            config.close();
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 关闭扩容落库时出错（继续关服）：{}",
                    e.getMessage(), e);
        }
    }

    /**
     * 读「按用户投递」的配置。
     *
     * <p><b>配置错误不能只让出站失效</b>：写错 {@code token} 而不报错，等于入站从「校验口令」
     * 退化成「任何人可踢人」；写错 {@code peers} 则会让运维以为跨服踢人生效了。
     * 所以这里让它抛（由 {@link #startPeerService} 的 catch 记 ERROR 并<b>不登记入站</b>，
     * 即失败方向是「拒绝远程踢人」，不是「静默放开」）。
     */
    private UserCallConfig loadUserCallConfig() {
        return UserCallConfig.loadConfigured().orElse(null);
    }

    /**
     * 按用户投递的入站操作（{@code user.call.kickOut}）：让别的进程能把本服的某个用户踢下线。
     *
     * <p><b>为什么无条件登记</b>：没有互调端口时它不可达（{@code PeerService} 没起来）；
     * 用「配了 peers 才登记」当条件会让「谁能踢我」取决于一份与它无关的配置
     * （与广播的教训同源：叶子节点也必须接受入站）。
     *
     * <p><b>为什么用 lambda 而不是方法引用</b>：{@code UserService.instance} 在<b>调用时</b>取，
     * 登记发生在启动早期，提前取会把「类初始化顺序」变成隐性前置条件。
     */
    private void registerMailDeliverOperation() {
        // 通道 A：跨服奖励走邮件。邮箱服务在 startMailbox() 才装，所以这里按调用时解析；
        // 未启用时回 MAIL_DISABLED（可重试的明确结论），而不是让整个互调服务起不来。
        PeerMailDeliverOperation.register(() ->
                MailboxRuntime.service().map(service -> (PeerMailDeliverOperation.Delivery) service::deliver));
    }

    private void registerUserCallOperations(UserCallConfig config) {
        String token = config == null ? "" : config.token();
        PeerKickOutOperation.register(
                (userId, prompt) -> UserService.instance.kickOutUser4Amdin(userId, prompt), token);
        // 登录网关的账号/用户解析：与踢人共用同一份互调口令配置。
        // 库不可用时它们抛异常（FAILED），不会返回假 id。
        PeerAccountResolveOperation.register(token);
        PeerUserResolveOperation.register(token);
        PeerAuthIdCardOperation.register(token);
    }

    /**
     * 装「按用户投递」的出站能力：GM 的显式 user id 通过它「本地优先 → 逐个问候选对端」。
     *
     * <p><b>未配置也装</b>（{@link UserCallDispatcher#localOnly(UserCallDispatcher.LocalTarget)}）：
     * 显式 id 在任何部署下都走同一条投递路径，区别只在候选为空。让 GM 分两条路走，
     * 「本地优先」的含义就会随部署漂移。
     */
    /**
     * 入站操作 {@code user.item.snapshot}：回答某个用户的物品快照（ITEM02 读侧）。
     *
     * <p><b>为什么单独 try/catch</b>：物品库的配置坏了不该把互调服务整体拖下水 ——
     * 那会连带让 {@code user.call.kickOut} 也失效（踢人是应急手段，比看背包更要紧）。
     * 这里记 ERROR 并保留「操作已登记但明确回 {@code ITEM_STORE_NOT_CONFIGURED}」的状态：
     * 调用方看到的是「这个部署没配物品库」，不是「操作不存在」。
     *
     * <p><b>为什么无条件登记</b>：与 {@code user.call.kickOut} 同一理由 ——
     * 「谁能查我」不该取决于我自己那份与它无关的配置。
     */
    private void registerUserItemOperation(UserCallConfig config) {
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
        String token = config == null ? "" : config.token();
        // 读快照总是登记：它缺库时能给出确定结论（ITEM_STORE_NOT_CONFIGURED），而不是「查不到」。
        PeerItemSnapshotOperation.register(() -> itemStore, token);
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

            // 溢出转邮件的投递口：**每次写时解析** MailboxRuntime（邮箱在本方法后段才装）。
            // 先绑一个引用会把「谁先初始化」变成隐性前置条件 —— 与离线发放、user.mail.deliver 同一做法。
            JournalItemCommandRecordStore commandStore = new JournalItemCommandRecordStore(
                    commandJournal, new JdbcItemCommandRecordStore(
                            itemStoreConfig.routerFor("user_item_command")));
            UserItemService itemService = new UserItemService(JsonlItemCatalog.INSTANCE, store,
                    new JournalItemAuditStore(ledgerJournal), commandStore,
                    () -> MailboxRuntime.service().map(mailbox -> mailbox::deliver));
            UserItemExchangeService exchangeService = new UserItemExchangeService(
                    JsonlItemCatalog.INSTANCE, itemService, commandStore);
            UserItemRuntime.install(itemService, exchangeService);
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
        // 发放（写）只在装配成功时登记：未装配就登记，对端拿到的是 ITEM_SERVICE_NOT_AVAILABLE
        // （语义 = 部署故障、值得重试），而「这个部署没有写入口」的正确表达是 UNSUPPORTED
        // （= 操作不存在）。读快照相反：它总是登记，因为它缺库时能给出确定结论
        // （ITEM_STORE_NOT_CONFIGURED），而不是「查不到」。
        if (UserItemRuntime.isAvailable()) {
            PeerItemGrantOperation.register(() -> UserItemRuntime.service().orElse(null), token);
            PeerItemExchangeOperation.register(
                    () -> UserItemRuntime.exchangeService().orElse(null), token);
            EngineLogger.defaultLog.info("<EngineRuntimeExtension> 物品发放入站操作已登记：{}"
                    + "（命令身份由调用方携带，服务端只校验与判重）",
                    PeerItemGrantOperation.OPERATION);
            EngineLogger.defaultLog.info("<EngineRuntimeExtension> 物品兑换入站操作已登记：{}"
                    + "（exchangeId 由调用方携带，扣/发在同一用户串行上下文执行）",
                    PeerItemExchangeOperation.OPERATION);
        }
    }


    /**
     * 按用户投递：<b>拓扑可用就自动推导</b>（{@code userId → 区号 → 单元 → nodeId → peerHostPort}），
     * 拓扑不可用就只问本地。
     *
     * <p><b>为什么不再看配置文件是否存在</b>：路由需要的信息全部在资源库（{@code ZoneConfig} /
     * {@code ZoneUnit} / {@code nodeconfig}）。要求运维额外维护一份「区 → 机器」的表，
     * 只会让「配了但配错」变成「GM 踢人报不在线」。配置文件现在只剩三件事：
     * 可选候选清单（解析失败时兜底）、单次超时、互调口令。
     *
     * <p><b>为什么「本机节点 id」是硬前提</b>：没有它就无法判断目标是不是本进程 —— 而
     * 「自己通过网络调自己」在单机部署里会让一次踢人凭空多一次超时。缺 nodeId 时降级为只问本地
     * 并打 INFO 说明原因（那种进程本来就跑不了区服：{@code LocalZoneMatcher.byNodeId} 也要它）。
     */
    private void installUserCall(UserCallConfig config) {
        UserCallDispatcher.LocalTarget local =
                (userId, prompt) -> UserService.instance.kickOutUser4Amdin(userId, prompt);
        UserCallConfig effective = config == null ? UserCallConfig.defaults() : config;
        int localNodeId = NodeIdConfig.configured().orElse(0);
        String notRoutingReason = null;
        if (localNodeId <= 0) {
            notRoutingReason = "本进程没有配置节点 id（-D" + NodeIdConfig.PROPERTY + "），无法把玩家定位到节点";
        } else if (!hasNodeDirectory()) {
            notRoutingReason = "资源库 nodeconfig 为空，没有任何节点的互调地址";
        }
        if (notRoutingReason != null) {
            UserCallRuntime.install(UserCallDispatcher.localOnly(local));
            EngineLogger.defaultLog.info("<EngineRuntimeExtension> 按用户投递只问本地：{}"
                    + "（单服部署正常；GM 显式 user id 不会跨进程）", notRoutingReason);
            return;
        }
        PlacementRuntime placement = this.placementRuntime;
        Supplier<PlacementSnapshot> placementSupplier = placement == null ? () -> null : placement::snapshot;
        PlacementStats placementStats = placement == null ? null : placement.stats();
        UserCallRouter router = new ZoneUserCallRouter(
                ZoneService.instance::getTopologySnapshot, localNodeId, effective.peers(),
                placementSupplier, placementStats);
        UserCallRuntime.install(new UserCallDispatcher(local, router, UserCallDispatcher.grpcCaller(effective)));
        EngineLogger.defaultLog.info("<EngineRuntimeExtension> 按用户投递已启用：按 userId → 区号 → 单元 → nodeId"
                        + " → nodeconfig.peerHostPort 自动推导（归属快照={}；fallbackPeers={} deadlineMs={} token={}）",
                placement == null ? "未安装（静态口径）" : placement.sourceName(),
                effective.peers().size(), effective.deadlineMs(), effective.tokenRequired() ? "required" : "none");
    }

    /**
     * 拓扑里是否有节点地址。
     *
     * <p>区服还没加载时按「没有拓扑」处理（{@code InfrastructureBootstrap} 先跑区服，
     * 正常路径不会走到 catch）；降级方向是「只问本地」，不会静默发网络请求。
     */
    private boolean hasNodeDirectory() {
        try {
            return ZoneService.instance.getTopologySnapshot().nodeDirectory().size() > 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 按配置装「配置刷新广播」：入站操作 {@code reload.config} +（配了 {@code peers} 时）出站扇出能力。
     *
     * <p><b>没配就不装</b>（单服部署的常态）：GM {@code reload_config broadcast} 会回一句
     * 「没启用」，而不是报 NPE。
     *
     * <p><b>配了文件就一定要登记入站</b>：星形扇出里绝大多数节点是<b>叶子</b>（只被通知、不扇出），
     * 它们没有理由配 {@code peers}。若把「有 peers」当成「接受入站」的前提，叶子节点就会收到
     * {@code UNSUPPORTED}，而那个响应与「根本没写这个操作」长得一模一样。
     *
     * <p><b>为什么目标里 reload 用 {@code ConfigCaches::reloadNow}</b>：与本地 GM 命令走<b>同一条</b>
     * 刷新路径 —— 两条路径各写一份必然漂移，而漂移的表现是「本地刷了、广播刷的不一样」。
     */
    private void registerReloadBroadcast() {
        ReloadBroadcastConfig config = ReloadBroadcastConfig.loadConfigured().orElse(null);
        if (config == null) {
            EngineLogger.defaultLog.info("<EngineRuntimeExtension> 未配置 {}，本进程既不发起也不接受配置刷新广播"
                    + "（单服部署正常）", ReloadBroadcastConfig.CONFIG_PATH_PROPERTY);
            return;
        }
        PeerReloadOperation.Target target = new PeerReloadOperation.Target() {
            @Override
            public String reload() {
                return reloadAllConfigs();
            }

            @Override
            public int kickAllOnlineUsers() {
                return UserService.instance.kickOutAllOnlineUsersForConfigUpdate();
            }

            @Override
            public String fingerprint() {
                return configFingerprint();
            }

            @Override
            public String reloadTables(String snapshotId) {
                // 从库取该快照 → 缓存 → 校验 → 原子替换（文件模式下会明确拒绝）。
                return ConfigTablesRuntime.applySnapshot(snapshotId);
            }

            @Override
            public String tablesSnapshotId() {
                return ConfigTablesRuntime.snapshotId();
            }

            @Override
            public String reloadParams() {
                // 只刷运营参数（GameParamCache），不动真配置与玩法配置：
                // GM 的参数发布只改了 config_param，刷另外两类是白读一次库。
                if (ActivityConfigCaches.paramsOrEmpty().isEmpty()) {
                    // 没配运营参数库的部署要明确拒绝，不能回「刷新成功」却什么都没刷。
                    throw new PeerCallRejectedException("UNSUPPORTED_PARAMS",
                            "本进程没有配置运营参数库（" + GameParamDb.CONFIG_PATH_PROPERTY
                                    + " 未设置），无法刷新参数");
                }
                return ActivityConfigCaches.reloadParamsNow();
            }
        };
        PeerReloadOperation.register(target, config);
        ReloadBroadcastRuntime.install(new ReloadBroadcast(config, ReloadBroadcast.grpcCaller(config),
                EngineRuntimeExtension::configFingerprint));
        EngineLogger.defaultLog.info("<EngineRuntimeExtension> 配置刷新广播已启用：peers={}（{}） deadlineMs={} token={}",
                config.peers().size(), config.enabled() ? "发起方：会扇出" : "叶子节点：只接受通知，不扇出",
                config.deadlineMs(), config.tokenRequired() ? "required" : "none");
    }

    /**
     * 刷新本进程的两类配置：真·游戏服配置（{@link ConfigCaches}）与活动配置
     * （{@link ActivityConfigCaches}）。
     *
     * <p><b>为什么由组合根拼，而不是让某一方去调另一方</b>：两类配置分属两个模块，
     * 互相不认识。{@code reload_config} 与跨进程广播要的是「本进程的两类配置都刷了」，
     * 这是组合根（本类）的职责。任一方失败都会抛出 —— 与重构前 {@code ConfigCaches.reloadNow()}
     * 在玩法配置刷新失败时也抛的语义一致（「玩法配置没刷上就踢人」等于让玩家重连后拿到的还是旧玩法）。
     *
     * @return 两类刷新的摘要（中间用空格分开，便于日志与 GM 回包）
     */
    static String reloadAllConfigs() {
        return ConfigCaches.reloadNow() + " " + ActivityConfigCaches.reloadNow();
    }

    /**
     * 本进程的完整配置指纹：真配置两段 + 活动配置一段。
     *
     * <p><b>为什么必须拼完整</b>：跨进程广播用指纹判断「对端需要重读吗」。只比真配置两段的话，
     * 一次「只发布了玩法配置」的刷新不会改变发起方指纹，对端就会回 {@code unchanged} 而不刷新 ——
     * 集群会长期停留在旧玩法版本，而两边的日志都正常。任一段未初始化时整体回
     * {@link ConfigFingerprint#NOT_INITIALIZED}：那说明配置链还没跑起来，谈不上「内容相同」。
     */
    static String configFingerprint() {
        String config = ConfigCaches.fingerprint();
        String activity = ActivityConfigCaches.fingerprint();
        if (ConfigFingerprint.NOT_INITIALIZED.equals(config)
                || ConfigFingerprint.NOT_INITIALIZED.equals(activity)) {
            return ConfigFingerprint.NOT_INITIALIZED;
        }
        return config + " " + activity;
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

    private void stopPeerService() {
        UserCallRuntime.uninstall();
        ReloadBroadcastRuntime.uninstall();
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
        // 物品库的池要在这里关：它只服务于互调入站操作，与互调服务同生命周期。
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
        PeerService current = peerService;
        peerService = null;
        if (current == null) {
            return;
        }
        try {
            current.close();
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<EngineRuntimeExtension> 关闭互调服务端时出错（继续关闭其它模块）：{}",
                    e.getMessage(), e);
        }
    }
}
