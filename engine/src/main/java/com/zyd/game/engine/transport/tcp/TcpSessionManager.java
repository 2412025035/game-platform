package com.zyd.game.engine.transport.tcp;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.session.SessionManager;

/**
 * TCP会话管理器，继承 {@link SessionManager} 的通用会话管理逻辑。
 *
 * @see SessionManager
 * @see TCPNettyEngine
 */
public class TcpSessionManager extends SessionManager {
	protected TcpSessionManager(GameServerEngine server) {
		super(server);
	}
}