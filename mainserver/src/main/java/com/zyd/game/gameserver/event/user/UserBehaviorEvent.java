package com.zyd.game.gameserver.event.user;

import com.zyd.game.gameserver.event.CommonSynEvent;
import com.zyd.game.gameserver.user.User;

/**
 * <b>玩家行为上报事件</b>：客户端上报一条行为（{@code typeId}），由订阅方决定怎么处理。
 *
 * <p>同步分发（{@link com.zyd.game.gameserver.event.CommonSynEvent}）：
 * 处理方就在上报命令的那条会话 lane 上跑。所以订阅方不要在这里做慢操作 ——
 * 它会拖住该会话的后续命令，而客户端看到的是「上报之后卡了一下」。
 */
public class UserBehaviorEvent extends CommonSynEvent {
    public final int typeId;

    public UserBehaviorEvent(User user, int typeId) {
        super(user);
        this.typeId = typeId;
    }
}
