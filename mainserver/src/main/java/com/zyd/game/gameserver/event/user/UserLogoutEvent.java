package com.zyd.game.gameserver.event.user;

import com.zyd.game.gameserver.event.CommonSynEvent;
import com.zyd.game.gameserver.user.User;

/**
 * 退出事件（会话结束时触发）
 */
public class UserLogoutEvent extends CommonSynEvent {
	
	public final long logoutTimeMS;
	public final String reason;

	public UserLogoutEvent(User user, String reason, long logoutTimeMS) {
		super(user);
		this.reason = reason;
		this.logoutTimeMS = logoutTimeMS;
	}
}
