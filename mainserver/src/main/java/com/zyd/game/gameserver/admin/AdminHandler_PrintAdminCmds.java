package com.zyd.game.gameserver.admin;

import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.engine.api.session.AdminRequestEvent;

import java.util.Map;
import java.util.Map.Entry;

class AdminHandler_PrintAdminCmds extends AdminHandler {

	public AdminHandler_PrintAdminCmds(String description) {
		super(description);
	}

	@Override
	public void handleEvent(AdminRequestEvent event) {
		StringBuilder sb = new StringBuilder(126).append('\n');
		// 默认管理员命令
		sb.append("stop/shutdown\t关服命令\n");
		// 自定义命令
		Map<String, AdminHandler> eventHandlerMap = AdminCommandDispatcher.HANDLERS;
		for (Entry<String, AdminHandler> e : eventHandlerMap.entrySet()) {
			sb.append(e.getKey()).append('\t').append(e.getValue().description).append('\n');
		}
		sb.append("total num=").append(eventHandlerMap.size() + 1).append('\n');
		sendAdminResponse(AdminResultCode.SUCCESS, sb.toString(), event.session);
	}

}
