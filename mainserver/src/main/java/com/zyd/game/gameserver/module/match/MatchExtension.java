package com.zyd.game.gameserver.module.match;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.crossserver.CrossServerRouterRuntime;
import com.zyd.game.gameserver.module.room.RoomRuntime;
import com.zyd.game.gameserver.user.UserService;
import com.zyd.game.gameserver.warzone.EngineLogSink;

import java.util.List;

/**
 * <b>通用匹配扩展</b>：装配匹配结果闭环（{@link MatchFlowService}）、登记 {@code match.found}
 * 入站操作与 {@code 2_5}/{@code 2_6} 监听器。
 *
 * <p>匹配是独立特性：本扩展依赖 {@link RoomRuntime} 查询已注册的 {@code RoomType}，
 * 但 {@code RoomExtension} 不反向依赖匹配。必须在 {@code RoomExtension} 之后、
 * {@code PeerExtension} 之前 init（前者提供房型表，后者启动即冻结入站操作表）。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用。
 */
public final class MatchExtension extends Extension {

    private ServerContext serverContext;
    private GameServerEngine engine;
    private MatchFlowService matchFlow;
    private MatchCommandListeners listeners;

    public MatchExtension(int id) {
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
            throw new IllegalStateException("<MatchExtension> 未拿到引擎上下文");
        }
        if (RoomRuntime.manager().isEmpty()) {
            throw new IllegalStateException("<MatchExtension> 必须在 RoomExtension 之后 init");
        }
        // 进房走路径 A（2_1 带 leaseEpoch）：不再签发一次性票据，也不装配票据 Redis。
        matchFlow = new MatchFlowService(
                () -> MatchFlowService.adapt(CrossServerRouterRuntime.current().orElse(null)),
                userId -> UserService.instance.getOnlineUserByUserId(userId),
                (cmd, message, target) -> serverContext.sendCmdPbResponse(cmd, message, List.of(target)),
                new EngineLogSink());
        MatchFlowRuntime.install(matchFlow);
        PeerMatchOperation.register(() -> MatchFlowRuntime.current().orElse(null));
        listeners = new MatchCommandListeners(serverContext);
        engine.getExtensionManager().addListeners(listeners);
        EngineLogger.defaultLog.info("<MatchExtension> 通用匹配运行时已安装");
    }

    @Override
    public void destroy() {
        if (matchFlow != null) {
            MatchFlowRuntime.uninstall(matchFlow);
            matchFlow = null;
        }
        listeners = null;
    }
}
