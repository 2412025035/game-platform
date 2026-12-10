package com.zyd.game.gameserver.user.mark;

import com.zyd.game.gameserver.event.EventBus;

/**
 * 用户标记事件处理器：{@code init()} 时把自己注册到公共同步事件总线（{@code EventBus.COMMON_SYN}）。
 */
public class UserMarkEventHandler {

    public static final UserMarkEventHandler INSTANCE = new UserMarkEventHandler();

    private UserMarkEventHandler() {
    }

    public void init() {
        EventBus.COMMON_SYN.register(this);
    }

    public void destroy() {
        EventBus.COMMON_SYN.unregister(this);
    }

/*    @Subscribe
    public void onTaskPointChange(TaskPointChangedEvent event) {
        if (event.taskPointId == TaskPointConst.RI_CHANG_JI_FEN_TASKPOINT_ID) {
            UserDateCounterService.INSTANCE.incr(event.user.getId(), new Date(), UserDateCounterKeys.RI_CHANG_JI_FEN.buildKey(), event.increment);
        }
        if (event.taskPointId == TaskPointConst.JUN_TUAN_HUO_YUE_JI_FEN_TASKPOINT_ID) {
            UserDateCounterService.INSTANCE.incr(event.user.getId(), new Date(), UserDateCounterKeys.JUN_TUAN_HUO_YUE_JI_FEN.buildKey(), event.increment);
        }
    }*/

}
