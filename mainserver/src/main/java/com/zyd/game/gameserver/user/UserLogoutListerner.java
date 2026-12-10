package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.event.user.UserLogoutEvent;

@FunctionalInterface
public interface UserLogoutListerner {
	
	public void onUserLogout(UserLogoutEvent event);

}
