package com.zyd.game.gameserver.admin;

import com.zyd.game.base.util.Strings;
import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.user.UserService;

import java.util.ArrayList;
import java.util.List;

class AdminHandler_RemoveOfflineUser extends AdminHandler {

	public AdminHandler_RemoveOfflineUser(String description) {
		super(description);
	}

	@Override
	public void handleEvent(AdminRequestEvent event) {
		if (event.cmdArgs.length <= 0) {
			sendAdminResponse(AdminResultCode.WRONG_ARGUMENTS, "need indicate args, like: remove_offline_user *|all|userId0[,userId1,userId2...]",
					event.session);
			return;
		}
		if ("*".equals(event.cmdArgs[0]) || "all".equalsIgnoreCase(event.cmdArgs[0])) {
			UserService.instance.clearOfflineCache();
			sendAdminResponse(AdminResultCode.SUCCESS, "clear offline cache ok!", event.session);
		} else {
			List<Long> userIdList = Strings.splitToLongs(event.cmdArgs[0], ",");
			List<Long> distinctUserIdList = new ArrayList<>();
			for (Long userId : userIdList) {
				if (!distinctUserIdList.contains(userId)) {
					distinctUserIdList.add(userId);
				}
			}
			UserService.instance.removeOfflineUsers(distinctUserIdList);
			sendAdminResponse(AdminResultCode.SUCCESS, "remove offline users ok!", event.session);
		}
	}

}
