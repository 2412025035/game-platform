package com.zyd.game.gameserver.module.doudizhu;

import java.util.List;
import java.util.Map;

import com.zyd.game.misc.room.core.GameHandler;
import com.zyd.game.misc.room.core.RoomType;
import com.zyd.game.misc.room.plugin.GamePlugin;

/**
 * <b>斗地主游戏插件</b>：声明斗地主房型与规则处理器，由组合根通过 {@code ServiceLoader} 注册。
 *
 * <p>房型 {@code doudizhu}：3 人桌、叫分超时 15s、出牌超时 20s。超时值目前为常量；
 * 等配置表（{@code config-tables}）接入后改为从表里读，处理器不变。
 */
public final class DoudizhuPlugin implements GamePlugin {

    /** 房型 id（客户端 {@code 2_0 CreateRoomReq.roomType} 传它）。 */
    public static final String ROOM_TYPE_ID = "doudizhu";

    /** 每桌座位数。 */
    public static final int SEATS = 3;

    /** 叫分超时（毫秒）。 */
    public static final long BID_TIMEOUT_MS = 15_000L;

    /** 出牌超时（毫秒）。 */
    public static final long PLAY_TIMEOUT_MS = 20_000L;

    @Override
    public List<RoomType> roomTypes() {
        return List.of(new RoomType(ROOM_TYPE_ID, DoudizhuHandler.GAME_TYPE, SEATS, SEATS, 0,
                Map.of(DoudizhuHandler.TIMEOUT_BID, BID_TIMEOUT_MS,
                        DoudizhuHandler.TIMEOUT_PLAY, PLAY_TIMEOUT_MS)));
    }

    @Override
    public List<GameHandler> gameHandlers() {
        return List.of(new DoudizhuHandler(BID_TIMEOUT_MS, PLAY_TIMEOUT_MS));
    }

    @Override
    public List<String> pushCommands() {
        return List.of(DoudizhuCommands.HINT, DoudizhuCommands.DEAL_NOTIFY, DoudizhuCommands.TURN_NOTIFY,
                DoudizhuCommands.PLAYED_NOTIFY, DoudizhuCommands.ERROR_NOTIFY);
    }
}
