package com.zyd.game.gameserver.event;

import com.zyd.game.gameserver.user.User;

public class CommonSynEvent {
	
	public final User user;
	
	public CommonSynEvent(User user) {
		this.user = user;
	}

}
