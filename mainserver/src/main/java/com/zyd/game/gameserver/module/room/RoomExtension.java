package com.zyd.game.gameserver.module.room;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.event.Subscribe;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.SessionCloseEvent;
import com.zyd.game.gameserver.module.room.runtime.CountingGameHandler;
import com.zyd.game.gameserver.module.room.runtime.RoomActorExecutor;
import com.zyd.game.gameserver.module.room.runtime.RoomActorRuntime;
import com.zyd.game.gameserver.monitor.MetricsRuntime;
import com.zyd.game.gameserver.monitor.MicrometerRoomMetrics;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.misc.room.core.RoomMetrics;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.misc.room.core.TimerScheduler;
import com.zyd.game.misc.room.plugin.GamePlugin;
import com.zyd.game.misc.room.plugin.GamePlugins;
import com.zyd.game.misc.room.runtime.LinksFactory;
import com.zyd.game.misc.room.runtime.RoomManager;
import com.zyd.game.misc.room.runtime.SettlementPort;

import java.security.SecureRandom;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * <b>通用房间扩展</b>：装配 {@link RoomManager}（房间 actor + 调度器计时器 + 推送出口）、
 * 注册房间命令监听器，并在会话关闭时把玩家标记为离线。
 *
 * <h2>房型装配</h2>
 * 具体游戏由 {@link GamePlugins} 发现，在发布运行时前一次注册。额外的 {@code room-debug} + {@link CountingGameHandler}
 * 只为让框架在没有任何游戏模块时也能被端到端验证。匹配流程由独立的匹配扩展装配，
 * 本扩展不依赖匹配模块。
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
        LinksFactory linksFactory = (roomId, type) -> new RoomPushLinks(serverContext);
        SettlementPort settlementPort = loggingSettlementPort();
        TimerScheduler.Factory timers = roomId ->
                RoomTimerScheduler.onServerScheduler(roomId, actors::submit);
        RoomManager manager = new RoomManager(
                new RoomActorExecutor(actors),
                linksFactory,
                settlementPort,
                timers,
                System::currentTimeMillis,
                new Random(new SecureRandom().nextLong()),
                roomMetrics == null ? RoomMetrics.NOOP : roomMetrics);
        if (roomMetrics != null) {
            roomMetrics.bindActiveRooms(manager::roomCount);
        }
        manager.registerRoomType(debugRoomType());
        manager.registerGameHandler(new CountingGameHandler());
        List<GamePlugin> plugins = GamePlugins.load();
        GamePlugins.register(manager, plugins);
        RoomRuntime.install(manager);

        // 跨服房间的下行投影（通道 C）转会话推送：必须在 peer 服务启动前登记。
        // 插件自己的推送命令字（3_*）也要一起登记成 room.game:<cmd>，否则对端推来会被当成未注册操作。
        PeerRoomPushOperation.register(() -> (cmd, message, target) ->
                serverContext.sendCmdPbResponse(cmd, message, List.of(target)), plugins);
        listeners = new RoomCommandListeners(serverContext);
        engine.getExtensionManager().addListeners(listeners);
        EngineLogger.defaultLog.info("<RoomExtension> 通用房间运行时已安装（调试房型 {}）",
                debugRoomType().typeId());
    }

    @Override
    public void destroy() {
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

    /**
     * 内置调试房型（R1 计数用）。
     *
     * @return 房型
     */
    static RoomType debugRoomType() {
        return new RoomType("room-debug", "counting", 2, 2, 0,
                Map.of("settlement", 30_000L, "offlineGrace", 60_000L));
    }

    /**
     * 不落库的结算端口（默认）：只记日志。真正的结算落库属于具体游戏，由游戏模块注入自己的端口。
     *
     * @return 端口
     */
    static SettlementPort loggingSettlementPort() {
        return fact -> EngineLogger.defaultLog.info(
                "<RoomSettlement> roundId={} roomId={} type={} summary={} participants={}",
                fact.roundId(), fact.roomId(), fact.roomTypeId(), fact.summary(),
                fact.participants().size());
    }
}
