package com.zyd.game.gameserver.peer;

import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.config.ConfigCaches;
import com.zyd.game.gameserver.config.ConfigFingerprint;
import com.zyd.game.gameserver.config.tables.ConfigTablesRuntime;
import com.zyd.game.gameserver.module.activity.config.ActivityConfigCaches;
import com.zyd.game.gameserver.module.activity.config.GameParamDb;
import com.zyd.game.gameserver.user.UserDAO;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.user.account.PeerAccountResolveOperation;
import com.zyd.game.gameserver.user.account.PeerAuthIdCardOperation;
import com.zyd.game.gameserver.user.item.PeerItemExchangeOperation;
import com.zyd.game.gameserver.user.item.PeerItemGrantOperation;
import com.zyd.game.gameserver.user.item.PeerItemPreviewOperation;
import com.zyd.game.gameserver.user.item.PeerItemSnapshotOperation;
import com.zyd.game.gameserver.user.item.UserItemRuntime;
import com.zyd.game.gameserver.user.login.PeerUserResolveOperation;
import com.zyd.game.gameserver.user.mail.MailboxRuntime;
import com.zyd.game.gameserver.user.pay.PeerPayDeliverOperation;
import com.zyd.game.gameserver.user.settlement.SettlementRuntime;
import com.zyd.game.gameserver.warzone.EngineLogSink;
import com.zyd.game.gameserver.zone.NodeIdConfig;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.gameserver.zone.placement.PlacementRuntime;
import com.zyd.game.gameserver.zone.placement.PlacementSnapshot;
import com.zyd.game.gameserver.zone.placement.PlacementStats;
import com.zyd.game.rpc.peer.PeerCallRejectedException;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * <b>互调模块扩展</b>：登记跨服 / GM 入站操作、启动 {@link PeerService}，并安装「按用户投递」的
 * 出站路由（{@link UserCallRuntime}）。
 *
 * <p><b>init 顺序</b>：物品的存储 / 刷库已由 {@code ItemStoreExtension} 装配，它在本扩展之前
 * init，因此这里登记物品操作时 {@link UserItemRuntime} 已就绪；归属快照由
 * {@link PlacementRuntime#current()} 读取（没起来时回落静态 {@code ZoneUnit.NodeId} 口径）。
 *
 * <p><b>为什么所有入站操作必须在 {@link PeerService#startIfConfigured} 之前登记</b>：
 * 服务定义在启动时固定（{@code PeerOperations#sealed}），之后登记不会生效，对端只会看到
 * {@code UNSUPPORTED}。
 *
 * <p><b>失败语义</b>：任一步抛异常都在这里 catch 并记 ERROR，不挡登录 / 战区 / 跨服出站 ——
 * 失败方向是「本进程不接受互调调用」，而不是进程起不来。
 *
 * <p><b>日志</b>：{@link PeerService} 自身会打一条启动 / 未启用 INFO（含端口与操作清单）；
 * 各操作的登记与路由明细只在 DEBUG，避免模块一多启动日志就刷屏。
 *
 * <p><b>destroy</b>：先卸 {@link UserCallRuntime} / {@link ReloadBroadcastRuntime}，再关入站服务。
 * 物品库的排空与关池由 {@code ItemStoreExtension} 负责；按 yaml 逆序，本扩展先停入站，
 * 之后才轮到物品库排空与关池，不会有新调用打到正在拆的物品服务上。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用。
 */
public final class PeerExtension extends Extension {

    /**
     * 互调服务端（入站方向）；{@code null} = 未配置或启动失败（已记 ERROR）。
     */
    private PeerService peerService;

    /**
     * 引擎按类名反射创建，<b>构造签名必须是 {@code (int id)}</b>：
     * {@code ExtensionManager.createExtensionInstance} 用的是 {@code getDeclaredConstructor(int.class)}。
     */
    public PeerExtension(int id) {
        super(id);
    }

    /**
     * 邮件 RPC 的跨节点转发器；{@code null} = 未配本进程节点 id，保持本地投递。
     *
     * <p>不传 {@code fallbackPeers}：邮件是写操作，解析不出归属时应当明确拒绝（{@code NO_ROUTE}），
     * 而不是把同一封邮件广播给若干候选节点。
     */
    static PeerMailSendOperation.Forwarder mailForwarder(UserCallConfig config) {
        return mailForwarder(NodeIdConfig.configured().orElse(0), config);
    }

    /**
     * 转发器装配本体（包内可见静态，便于直接验证两个分支）；{@code localNodeId <= 0} → {@code null}。
     *
     * <p>单参重载只负责读 {@link NodeIdConfig}：测试类路径自带 {@code msConfig.xml}（{@code NodeId=1}），
     * 所以「未配节点 id」这一分支只能经本重载传入 {@code <=0} 来观测。
     */
    static PeerMailSendOperation.Forwarder mailForwarder(int localNodeId, UserCallConfig config) {
        if (localNodeId <= 0) {
            return null;
        }
        UserCallConfig effective = config == null ? UserCallConfig.defaults() : config;
        PlacementRuntime placement = PlacementRuntime.current().orElse(null);
        Supplier<PlacementSnapshot> placementSupplier = placement == null ? () -> null : placement::snapshot;
        PlacementStats placementStats = placement == null ? null : placement.stats();
        UserCallRouter router = new ZoneUserCallRouter(
                ZoneService.instance::getTopologySnapshot, localNodeId, List.of(),
                placementSupplier, placementStats);
        return new PeerMailSendForwarder(PeerExtension::locallyRouted, router,
                PeerMailSendForwarder.grpcSender(effective));
    }

    /**
     * 本机 {@code UserDbRouteTable} 能查到该玩家的资产库别名 = 收件人归本进程。
     */
    private static boolean locallyRouted(long userId) {
        try {
            com.zyd.game.gameserver.zone.config.ZoneTopologySnapshot snapshot =
                    ZoneService.instance.getTopologySnapshot();
            return snapshot != null && snapshot.userDbRouteTable().userDbAliasOfUser(userId).isPresent();
        } catch (RuntimeException e) {
            // 拓扑还没加载完：按「本机不确定归自己」处理，让路由再判；查不到路由会明确拒绝。
            return false;
        }
    }

    /**
     * 对端地址簿：<b>唯一来源</b>是资源库 {@code nodeconfig}，每次调用时按当前拓扑取，
     * 从而「热更加节点」不需要重启。
     *
     * <p>本节点（{@link NodeIdConfig}）会被跳过 —— 自己通过网络调自己会凭空多一次超时。
     * 拓扑不可用（区服还没加载）时返回空：单服行为，不会静默发网络请求。
     */
    private static ReloadBroadcast.Peers nodeConfigPeers() {
        return new ReloadBroadcast.Peers() {
            @Override
            public List<String> all() {
                com.zyd.game.gameserver.zone.config.NodeDirectory directory = directory();
                int localNodeId = NodeIdConfig.configured().orElse(0);
                List<String> peers = new ArrayList<String>();
                for (Integer nodeId : directory.nodeIds()) {
                    if (nodeId.intValue() == localNodeId) {
                        continue;
                    }
                    directory.peerHostPortOf(nodeId.intValue()).ifPresent(peers::add);
                }
                return peers;
            }

            @Override
            public java.util.Optional<String> of(int nodeId) {
                return directory().peerHostPortOf(nodeId);
            }

            private com.zyd.game.gameserver.zone.config.NodeDirectory directory() {
                try {
                    com.zyd.game.gameserver.zone.config.NodeDirectory directory =
                            ZoneService.instance.getTopologySnapshot().nodeDirectory();
                    return directory == null
                            ? com.zyd.game.gameserver.zone.config.NodeDirectory.empty() : directory;
                } catch (RuntimeException e) {
                    return com.zyd.game.gameserver.zone.config.NodeDirectory.empty();
                }
            }
        };
    }

    /**
     * 刷新本进程的两类配置：真·游戏服配置（{@link ConfigCaches}）与活动配置
     * （{@link ActivityConfigCaches}）。
     *
     * <p><b>为什么由 {@code PeerExtension} 拼，而不是让某一方去调另一方</b>：两类配置分属两个模块，
     * 互相不认识。{@code reload_config} 与跨进程广播要的是「本进程的两类配置都刷了」，
     * 这是互调装配侧的职责。任一方失败都会抛出 —— 与重构前 {@code ConfigCaches.reloadNow()}
     * 在玩法配置刷新失败时也抛的语义一致（「玩法配置没刷上就踢人」等于让玩家重连后拿到的还是旧玩法）。
     *
     * @return 两类刷新的摘要（中间用空格分开，便于日志与 GM 回包）
     */
    private static String reloadAllConfigs() {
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
    private static String configFingerprint() {
        String config = ConfigCaches.fingerprint();
        String activity = ActivityConfigCaches.fingerprint();
        if (ConfigFingerprint.NOT_INITIALIZED.equals(config)
                || ConfigFingerprint.NOT_INITIALIZED.equals(activity)) {
            return ConfigFingerprint.NOT_INITIALIZED;
        }
        return config + " " + activity;
    }

    @Override
    public void destroy() {
        UserCallRuntime.uninstall();
        ReloadBroadcastRuntime.uninstall();
        PeerService current = peerService;
        peerService = null;
        if (current == null) {
            return;
        }
        try {
            current.close();
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<PeerExtension> 关闭互调服务端时出错（继续关闭其它模块）：{}",
                    e.getMessage(), e);
        }
    }

    /**
     * 读「按用户投递」的配置。
     *
     * <p><b>配置错误不能只让出站失效</b>：写错 {@code token} 而不报错，等于入站从「校验口令」
     * 退化成「任何人可踢人」；写错 {@code peers} 则会让运维以为跨服踢人生效了。
     * 所以这里让它抛（由 {@link #init()} 的 catch 记 ERROR 并<b>不登记入站</b>，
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
     */
    private void registerUserCallOperations(UserCallConfig config) {
        String token = config == null ? "" : config.token();
        PeerKickOutOperation.register(
                (userId, prompt) -> UserService.instance.kickOutUser4Amdin(userId, prompt), token);
        // 登录网关的账号/用户解析：与踢人共用同一份互调口令配置。
        // 库不可用时它们抛异常（FAILED），不会返回假 id。
        PeerAccountResolveOperation.register(token);
        PeerUserResolveOperation.register(token);
        com.zyd.game.gameserver.user.login.PeerUserRolesOperation.register(token);
        PeerAuthIdCardOperation.register(token);
    }

    /**
     * 物品相关入站操作：快照读总是登记（缺库时明确回 {@code ITEM_STORE_NOT_CONFIGURED}），
     * 发放 / 预览 / 兑换只在写服务可用时登记（不可用时不登记 = 对端看到 {@code UNSUPPORTED}，
     * 即「这个部署没有写入口」，而不是「部署故障、值得重试」）。
     */
    private void registerUserItemOperations(UserCallConfig config) {
        String token = config == null ? "" : config.token();
        // 用户存在性查 userdata，不能由物品行推断；在线用户直接视为存在，离线才查库。
        PeerItemSnapshotOperation.register(() -> UserItemRuntime.itemStore().orElse(null), token,
                new PeerItemSnapshotOperation.UserDirectory(
                        userId -> UserService.instance.isOnline(userId),
                        userId -> UserDAO.selectUserData(userId) != null));
        if (UserItemRuntime.isAvailable()) {
            PeerItemGrantOperation.register(() -> UserItemRuntime.service().orElse(null), token);
            PeerItemPreviewOperation.register(() -> UserItemRuntime.service().orElse(null), token);
            PeerItemExchangeOperation.register(
                    () -> UserItemRuntime.exchangeService().orElse(null), token);
            EngineLogger.defaultLog.debug("<PeerExtension> 物品发放 / 预览 / 兑换入站操作已登记：{}、{}、{}",
                    PeerItemGrantOperation.OPERATION, PeerItemPreviewOperation.OPERATION,
                    PeerItemExchangeOperation.OPERATION);
        }
    }

    /**
     * 跨服奖励走邮件的入站操作。邮箱服务由 {@code MailboxExtension} 安装（yaml 中先于本扩展），
     * 这里按调用时解析；未启用时回 MAIL_DISABLED（可重试的明确结论），
     * 而不是让整个互调服务起不来。
     */
    private void registerMailDeliverOperation() {
        PeerMailDeliverOperation.register(() ->
                MailboxRuntime.service().map(service -> (PeerMailDeliverOperation.Delivery) service::deliver));
    }

    @Override
    public void init() {
        try {
            // 入站操作必须在 PeerService 启动**之前**登记：服务定义在启动时固定，
            // 之后登记不会生效，对端只会看到 UNSUPPORTED（见 PeerOperations#sealed）。
            registerReloadBroadcast();
            UserCallConfig userCallConfig = loadUserCallConfig();
            registerUserCallOperations(userCallConfig);
            registerUserItemOperations(userCallConfig);
            registerMailDeliverOperation();
            registerSettlementApplyOperation();
            registerPayDeliverOperation(userCallConfig);
            registerMailSendOperation(userCallConfig);
            installUserCall(userCallConfig);
            peerService = PeerService.startIfConfigured(new EngineLogSink()).orElse(null);
        } catch (RuntimeException e) {
            peerService = null;
            EngineLogger.defaultLog.error("<PeerExtension> 互调服务端启动失败，本进程不接受跨服 / GM 的"
                    + "互调调用（登录、战区与出站跨服不受影响）：{}", e.getMessage(), e);
        }
    }

    /**
     * GM 指定玩家邮件的入站操作（{@code user.mail.send}）：收件人不归本进程时按拓扑转发到归属节点。
     *
     * <p><b>为什么需要转发</b>：GM 只配一个固定入口，而 {@code UserDbRouteTable} 只含本机的区服；
     * 入口碰上别的节点的玩家时本地解析不出分片，只能转给 {@code ZoneUserCallRouter} 推导出的节点。
     * 本机路由表能查到收件人的库别名时仍本地投递（单服 / 滚动升级期间与旧行为一致）；
     * 没配节点 id 时整条转发不启用，退化成「只做本地投递」。
     */
    private void registerMailSendOperation(UserCallConfig config) {
        String token = config == null ? "" : config.token();
        PeerMailSendOperation.register(token, mailForwarder(config));
    }

    /**
     * 跨服结算回源的入站操作（{@code user.settlement.apply}）。
     *
     * <p><b>总是登记</b>：结算服务由物品库装配（{@code ItemStoreExtension}，在 yaml 里更早），
     * 这里按调用时解析。没装配时处理器会明确抛「不可用」（部署故障），而不是让对端看到
     * {@code UNSUPPORTED}（那看起来像「这个部署没有结算功能」）。
     */
    private void registerSettlementApplyOperation() {
        PeerSettlementApplyOperation.register(() -> SettlementRuntime.service().orElse(null));
    }

    /**
     * 支付发货的入站操作（{@code user.pay.deliver}）：支付入口（{@code paymentserver}）把一笔已落账的订单
     * 请求到这里发货。
     *
     * <p><b>物品写服务可用才登记</b>：与发放 / 兑换同口径 —— 不可用时不登记，对端看到
     * {@code UNSUPPORTED}（=「这个部署没有写入口」），而不是一个「部署故障、值得重试」的业务拒绝。
     * 邮件通道不依赖物品库，但一笔订单的通道在建单时已冻结；没有物品写服务的部署本来就无法交付任何订单。
     *
     * <p><b>口令</b>：能凭空造资产，生产必须与支付入口配置同一个 token。
     */
    private void registerPayDeliverOperation(UserCallConfig config) {
        if (!UserItemRuntime.isAvailable()) {
            return;
        }
        String token = config == null ? "" : config.token();
        PeerPayDeliverOperation.register(() -> UserItemRuntime.service().orElse(null), token,
                () -> MailboxRuntime.service().map(service -> (PeerMailDeliverOperation.Delivery) service::deliver));
        EngineLogger.defaultLog.debug("<PeerExtension> 支付发货入站操作已登记：{}",
                PeerPayDeliverOperation.OPERATION);
    }

    /**
     * 装「按用户投递」的出站能力：GM 的显式 user id 通过它「本地优先 → 逐个问候选对端」。
     *
     * <p><b>未配置也装</b>（{@link UserCallDispatcher#localOnly(UserCallDispatcher.LocalTarget)}）：
     * 显式 id 在任何部署下都走同一条投递路径，区别只在候选为空。让 GM 分两条路走，
     * 「本地优先」的含义就会随部署漂移。
     *
     * <p><b>拓扑可用就自动推导</b>（{@code userId → 区号 → 单元 → nodeId → peerHostPort}）；
     * 拓扑不可用就只问本地。归属快照从 {@link PlacementRuntime#current()} 取，
     * 没装时路由回落到静态 {@code ZoneUnit.NodeId}。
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
            EngineLogger.defaultLog.debug("<PeerExtension> 按用户投递只问本地：{}"
                    + "（单服部署正常；GM 显式 user id 不会跨进程）", notRoutingReason);
            return;
        }
        PlacementRuntime placement = PlacementRuntime.current().orElse(null);
        Supplier<PlacementSnapshot> placementSupplier = placement == null ? () -> null : placement::snapshot;
        PlacementStats placementStats = placement == null ? null : placement.stats();
        UserCallRouter router = new ZoneUserCallRouter(
                ZoneService.instance::getTopologySnapshot, localNodeId, effective.peers(),
                placementSupplier, placementStats);
        UserCallRuntime.install(new UserCallDispatcher(local, router, UserCallDispatcher.grpcCaller(effective)));
        EngineLogger.defaultLog.debug("<PeerExtension> 按用户投递已启用：按 userId → 区号 → 单元 → nodeId"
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
     * 登记「配置刷新」的入站操作与广播能力。
     *
     * <p><b>入站总是登记</b>：这是代码里的注册决定，不取决于配置是否有值 ——
     * 「本进程接受刷新通知」是扩展的职责，配置只提供超时与口令。
     *
     * <p><b>收件人来自资源库</b>：{@link ReloadBroadcast.Peers} 每次按<b>当前</b>拓扑取地址
     * （{@code nodeconfig.peerHostPort}），所以只能有一个节点时就是叶子节点（只收不发）。
     * 要临时只通知某几台，GM 用 {@code reload_config broadcast node=3}，不落到配置里。
     *
     * <p><b>为什么目标里 reload 用 {@code ConfigCaches::reloadNow}</b>：与本地 GM 命令走<b>同一条</b>
     * 刷新路径 —— 两条路径各写一份必然漂移，而漂移的表现是「本地刷了、广播刷的不一样」。
     */
    private void registerReloadBroadcast() {
        ReloadBroadcastConfig config = ReloadBroadcastConfig.loadConfigured()
                .orElseGet(ReloadBroadcastConfig::defaults);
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
        ReloadBroadcast broadcast = new ReloadBroadcast(config, ReloadBroadcast.grpcCaller(config),
                nodeConfigPeers(), PeerExtension::configFingerprint);
        ReloadBroadcastRuntime.install(broadcast);
        EngineLogger.defaultLog.debug("<PeerExtension> 配置刷新入站已登记；广播收件人按 nodeconfig "
                        + "自动取（当前 {} 台）deadlineMs={} token={}",
                broadcast.peers().size(),
                config.deadlineMs(), config.tokenRequired() ? "required" : "none");
    }
}
