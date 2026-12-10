package com.zyd.game.gameserver.event.user;

import com.zyd.game.gameserver.event.CommonSynEvent;
import com.zyd.game.gameserver.user.User;

/**
 * 用户在线秒数变化事件（{@link CommonSynEvent} 的子类）：构造时携带发生变化的用户。
 */
public class UserOnlineSecondChangeEvent extends CommonSynEvent {

    public UserOnlineSecondChangeEvent(User user) {
        super(user);
    }

}
