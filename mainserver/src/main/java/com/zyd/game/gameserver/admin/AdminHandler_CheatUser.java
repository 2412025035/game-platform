package com.zyd.game.gameserver.admin;

import com.zyd.game.base.util.Strings;
import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.user.UserConst;
import com.zyd.game.gameserver.user.UserService;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

class AdminHandler_CheatUser extends AdminHandler {

	public AdminHandler_CheatUser(String description) {
		super(description);
	}

	@Override
	public void handleEvent(AdminRequestEvent event) {
		Session session = event.session;
		String[] cmdArgs = event.cmdArgs;
		switch (cmdArgs[0]) {
		case "get": {
			String message = String.format("current cheat user ids=%s", Strings.join(UserService.instance.getCheatUserIds(), ","));
			sendAdminResponse(AdminResultCode.SUCCESS, message, session);
			return;
		}
		case "clear": {
			List<Long> clearCheatUserIds = UserService.instance.clearCheatUserIds();
			String message = String.format("clear cheat user suc! clear user ids=%s", Strings.join(clearCheatUserIds, ","));
			sendAdminResponse(AdminResultCode.SUCCESS, message, session);
			return;
		}
		case "add": {
			List<Long> userIds = Strings.splitToLongs(cmdArgs[1], ",");
			UserService.instance.addCheatUserIds(userIds);
			List<Long> distinctUserIdList = new ArrayList<>();
			for (Long userId : userIds) {
				if (!distinctUserIdList.contains(userId)) {
					distinctUserIdList.add(userId);
					UserService.instance.kickOutUser4Amdin(userId, UserConst.LOGIN_PROMPT_CHEAT);
				}
			}
			String message = String.format("add cheat user suc! current cheat user ids=%s", Strings.join(UserService.instance.getCheatUserIds(), ","));
			sendAdminResponse(AdminResultCode.SUCCESS, message, session);
			return;
		}
		case "remove": {
			List<Long> userIds = Strings.splitToLongs(cmdArgs[1], ",");
			UserService.instance.removeCheatUserIds(userIds);
			String message = String.format("remove cheat user suc! current cheat user ids=%s", Strings.join(UserService.instance.getCheatUserIds(), ","));
			sendAdminResponse(AdminResultCode.SUCCESS, message, session);
			return;
		}
		default:
			String message = String.format("unknown cmd=%s, support cmd format=%s", Arrays.toString(cmdArgs), "get|clear|add <userIds>|remove <userIds>");
			sendAdminResponse(AdminResultCode.UNKNOWN_CMD, message, session);
			return;
		}
	}

}
