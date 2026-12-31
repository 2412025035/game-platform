package com.zyd.game.gameserver.game.doudizhu;

import com.zyd.game.gameserver.module.doudizhu.DoudizhuPlugin;
import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.module.room.RoomRuntime;
import com.zyd.game.misc.room.runtime.RoomManager;

/**
 * <b>斗地主扩展</b>：房间扩展已通过 SPI 安装 {@link DoudizhuPlugin}，这里只注册客户端入口。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用。
 */
public final class DoudizhuExtension extends Extension {

    private ServerContext serverContext;
    private GameServerEngine engine;
    private DoudizhuListeners listeners;

    public DoudizhuExtension(int id) {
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
            throw new IllegalStateException("<DoudizhuExtension> 未拿到引擎上下文");
        }
        RoomManager manager = RoomRuntime.manager().orElseThrow(() ->
                new IllegalStateException("<DoudizhuExtension> 必须在 RoomExtension 之后 init"));
        if (manager.findRoomType(DoudizhuPlugin.ROOM_TYPE_ID) == null) {
            throw new IllegalStateException("<DoudizhuExtension> 未加载斗地主房间插件");
        }
        listeners = new DoudizhuListeners(serverContext);
        engine.getExtensionManager().addListeners(listeners);
        EngineLogger.defaultLog.info("<DoudizhuExtension> 斗地主已注册：roomType={} seats={}",
                DoudizhuPlugin.ROOM_TYPE_ID, DoudizhuPlugin.SEATS);
    }

    @Override
    public void destroy() {
        listeners = null;
    }

}
