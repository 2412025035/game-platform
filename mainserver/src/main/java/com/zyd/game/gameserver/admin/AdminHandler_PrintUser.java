package com.zyd.game.gameserver.admin;

import com.zyd.game.base.util.Strings;
import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.user.UserService;

import java.util.List;

class AdminHandler_PrintUser extends AdminHandler {

	public AdminHandler_PrintUser(String description) {
		super(description);
	}

	@Override
	public void handleEvent(AdminRequestEvent event) {
		List<Long> onlineUserIdList = UserService.instance.getOnlineUserIdList();
		StringBuilder sb = new StringBuilder(126).append('\n');
		sb.append("total online user num=").append(onlineUserIdList.size()).append('\n');
		sb.append("user id list=").append(Strings.join(onlineUserIdList, ',')).append('\n');
		sendAdminResponse(AdminResultCode.SUCCESS, sb.toString(), event.session);
	}

}
