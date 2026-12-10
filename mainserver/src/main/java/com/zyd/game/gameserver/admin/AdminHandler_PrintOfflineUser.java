package com.zyd.game.gameserver.admin;

import com.zyd.game.base.util.Strings;
import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.user.UserService;

import java.util.List;

class AdminHandler_PrintOfflineUser extends AdminHandler {

	public AdminHandler_PrintOfflineUser(String description) {
		super(description);
	}

	@Override
	public void handleEvent(AdminRequestEvent event) {
		List<Long> offlineUserIdList = UserService.instance.getOfflineUserIds();
		String sb ="total online user num=" + offlineUserIdList.size() + '\n' +
				"offline user id list=" + Strings.join(offlineUserIdList, ',') + '\n';
		sendAdminResponse(AdminResultCode.SUCCESS, sb, event.session);
	}

}
