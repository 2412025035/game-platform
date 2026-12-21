package com.zyd.game.gameserver.module.doudizhu;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.module.room.RoomRuntime;
import com.zyd.game.gameserver.module.room.runtime.RoomManager;
import com.zyd.game.misc.room.core.GameHandler;
import com.zyd.game.misc.room.core.RoomType;

/**
 * <b>斗地主扩展</b>：把斗地主的房型与游戏插件注册进通用房间运行时。
 *
 * <h2>顺序</h2>
 * 必须在 {@code RoomExtension} 之后 init（房间运行时由它安装）；本扩展自己不建运行时，
 * 只往 {@link RoomManager} 里注册类型与插件。
 *
 * <h2>超时参数为什么是常量</h2>
 * 目前没有按房型配置的来源；等配置表（{@code config-tables}）接入后改为从表里读，
 * 那时只需要换 {@link #bidTimeoutMs()} / {@link #playTimeoutMs()} 的来源，插件不变。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用。
 */
public final class DoudizhuExtension extends Extension {

    /** 斗地主房型 id（客户端 {@code 2_0 CreateRoomReq.roomType} 传它）。 */
    public static final String ROOM_TYPE_ID = "doudizhu";

    /** 每桌座位数。 */
    public static final int MAX_SEATS = 3;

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
        manager.registerRoomType(new RoomType(ROOM_TYPE_ID, DoudizhuHandler.GAME_TYPE, MAX_SEATS, MAX_SEATS, 0,
                java.util.Map.of(DoudizhuHandler.TIMEOUT_BID, bidTimeoutMs(),
                        DoudizhuHandler.TIMEOUT_PLAY, playTimeoutMs())));
        manager.registerGameHandler(new DoudizhuHandler(bidTimeoutMs(), playTimeoutMs()));
        listeners = new DoudizhuListeners(serverContext);
        engine.getExtensionManager().addListeners(listeners);
        EngineLogger.defaultLog.info("<DoudizhuExtension> 斗地主已注册：roomType={} seats={}",
                ROOM_TYPE_ID, MAX_SEATS);
    }

    @Override
    public void destroy() {
        listeners = null;
    }

    /** 叫分超时（毫秒）。 */
    static long bidTimeoutMs() {
        return 15_000L;
    }

    /** 出牌超时（毫秒）。 */
    static long playTimeoutMs() {
        return 20_000L;
    }

    /** 便于测试替换插件实例的注册视图。 */
    static GameHandler handler(long bidTimeoutMs, long playTimeoutMs) {
        return new DoudizhuHandler(bidTimeoutMs, playTimeoutMs);
    }
}
