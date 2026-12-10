package com.zyd.game.gameserver.admin;

import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.AdminRequestEvent;

class AdminHandler_Copyright extends AdminHandler {

	public AdminHandler_Copyright(String description) {
		super(description);
	}

	@Override
	public void handleEvent(AdminRequestEvent event) {
		Session session = event.session;
		String message = "Copyright(C)2026 zyd,All Rights Reserved.";
		sendAdminResponse(AdminResultCode.SUCCESS, message, session);
	}

}
