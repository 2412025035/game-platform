package com.zyd.game.gameserver.module.room;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.event.Subscribe;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.SessionCloseEvent;
import com.zyd.game.gameserver.module.room.runtime.CountingGameHandler;
import com.zyd.game.gameserver.module.room.runtime.RoomActorRuntime;
import com.zyd.game.gameserver.module.room.runtime.RoomHost;
import com.zyd.game.gameserver.monitor.MetricsRuntime;
import com.zyd.game.gameserver.monitor.MicrometerRoomMetrics;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.misc.room.core.RoomMetrics;
import com.zyd.game.misc.room.runtime.RoomManager;

import java.security.SecureRandom;
import java.util.Random;

/**
 * <b>通用房间扩展</b>：装配 {@link RoomManager}（房间 actor + 调度器计时器 + 推送出口）、
 * 注册房间命令监听器，并在会话关闭时把玩家标记为离线。
 *
 * <h2>为什么这里只注册一个调试房型</h2>
 * 房间核心是通用的：具体游戏（斗地主等）在自己的扩展里注册 {@code RoomType} 与
 * {@code GameHandler}。本扩展注册 {@code room-debug} + {@link CountingGameHandler}
 * 只为让框架在没有任何游戏模块时也能被端到端验证。
 *
 * <h2>顺序</h2>
 * 房间运行时依赖 actor 入口与调度器，二者都在引擎启动后可用；本扩展在 yaml 里
 * 放在用户模块之后即可（回包要用会话）。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用。
 */
public final class RoomExtension extends Extension {

    private ServerContext serverContext;
    private GameServerEngine engine;
    private RoomCommandListeners listeners;
    private MatchFlowService matchFlow;

    public RoomExtension(int id) {
        super(id);
    }

    @Override
    public void setServerContext(ServerContext server) {
        this.serverContext = server;
        if (server instanceof GameServerEngine gameServerEngine) {
            this.engine = gameServerEngine;
        }
        super.setServerContext(server);
    }

    @Override
    public void init() {
        if (serverContext == null || engine == null) {
            throw new IllegalStateException("<RoomExtension> 未拿到引擎上下文");
        }
        RoomActorRuntime actors = RoomActorRuntime.instance();
        actors.ensureRegistered();
        // 指标：只在 MetricsRuntime 已启用（配置了 metrics.port）时接入；否则用 NOOP，不注册任何 Meter。
        MetricsRuntime metricsRuntime = MetricsRuntime.current();
        MicrometerRoomMetrics roomMetrics = metricsRuntime == null
                ? null : new MicrometerRoomMetrics(metricsRuntime.registry());
        RoomManager manager = new RoomManager(
                RoomHost.localExecutor(actors),
                RoomHost.localLinks(serverContext),
                RoomHost.loggingSettlementPort(),
                RoomHost.localTimers(actors),
                System::currentTimeMillis,
                new Random(new SecureRandom().nextLong()),
                roomMetrics == null ? RoomMetrics.NOOP : roomMetrics);
        if (roomMetrics != null) {
            roomMetrics.bindActiveRooms(manager::roomCount);
        }
        manager.registerRoomType(RoomHost.debugRoomType());
        manager.registerGameHandler(new CountingGameHandler());
        RoomRuntime.install(manager);

        // 跨服房间的下行投影（通道 C）转会话推送：必须在 peer 服务启动前登记。
        PeerRoomPushOperation.register(() -> (cmd, message, target) ->
                serverContext.sendCmdPbResponse(cmd, message, java.util.List.of(target)));
        // 匹配结果闭环（match.found → room.create → 绑定映射 → 2_103）与 2_104 回执。
        // 房间票据（A5-L）：按系统属性 ticket.redis.host/port/db 装配（启动参数 -D 提供）；
        // 未配置时 ticketStore 为 null，不签票，路径 A（leaseEpoch 进房）照常。
        matchFlow = new MatchFlowService(
                () -> MatchFlowService.adapt(
                        com.zyd.game.gameserver.crossserver.CrossServerRouterRuntime.current().orElse(null)),
                userId -> com.zyd.game.gameserver.user.UserService.instance.getOnlineUserByUserId(userId),
                (cmd, message, target) -> serverContext.sendCmdPbResponse(cmd, message, java.util.List.of(target)),
                new com.zyd.game.gameserver.warzone.EngineLogSink(),
                com.zyd.game.rpc.ticket.RoomTicketRedis.openIfConfigured(),
                MatchFlowService.DEFAULT_TICKET_TTL_SECONDS);
        MatchFlowRuntime.install(matchFlow);
        PeerMatchOperation.register(() -> MatchFlowRuntime.current().orElse(null));

        listeners = new RoomCommandListeners(serverContext);
        engine.getExtensionManager().addListeners(listeners);
        EngineLogger.defaultLog.info("<RoomExtension> 通用房间运行时已安装（调试房型 {}）",
                RoomHost.debugRoomType().typeId());
    }

    @Override
    public void destroy() {
        if (matchFlow != null) {
            MatchFlowRuntime.uninstall(matchFlow);
            matchFlow = null;
        }
        RoomRuntime.uninstall();
        listeners = null;
    }

    /**
     * 会话关闭：把该玩家在房间里标记离线（对局中启动宽限计时，宽限后转托管）。
     */
    @Subscribe
    public void onSessionClose(SessionCloseEvent event) {
        RoomCommandListeners current = listeners;
        if (current == null) {
            return;
        }
        User user = event.session.getPropValue(User.class);
        if (user != null) {
            current.onSessionClose(user.getId());
        }
    }
}
