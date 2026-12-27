package com.zyd.game.misc.room.runtime;

import com.zyd.game.misc.room.core.RoomLinks;
import com.zyd.game.misc.room.core.RoomType;

/**
 * 为房间创建副作用出口（推送实现）。
 */
@FunctionalInterface
public interface LinksFactory {

    /**
     * @param roomId   房号
     * @param roomType 房型
     * @return 该房间专属的推送出口
     */
    RoomLinks create(String roomId, RoomType roomType);
}
