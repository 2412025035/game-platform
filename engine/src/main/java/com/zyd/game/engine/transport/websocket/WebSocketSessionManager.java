package com.zyd.game.engine.transport.websocket;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.session.SessionManager;

/**
 * WebSocket会话管理器，继承 {@link SessionManager} 的通用会话管理逻辑。
 *
 * @see SessionManager
 * @see WebSocketNettyEngine
 */
public class WebSocketSessionManager extends SessionManager {
	WebSocketSessionManager(GameServerEngine server) {
		super(server);
	}
}