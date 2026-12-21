package com.zyd.game.gameserver.module.room;

import java.util.function.Function;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.gameserver.user.User;

/**
 * 用例辅助：房间协议的下行投影。
 *
 * <p>{@link RoomPushLinks} 的「可注入在线用户查询」构造器是包内可见的（生产不该有第二个入口），
 * 所以别的包的用例经本类拿到同一条真实投影路径，而不是复制一份 {@code stateMessage} 的拼装逻辑。
 */
public final class RoomTestLinks {

    private RoomTestLinks() {
    }

    /**
     * @param server      假引擎上下文
     * @param onlineUsers userId → 在线用户；离线返回 {@code null}
     * @return 真实的房间下行投影
     */
    public static RoomPushLinks of(ServerContext server, Function<Long, User> onlineUsers) {
        return new RoomPushLinks(server, onlineUsers);
    }
}
