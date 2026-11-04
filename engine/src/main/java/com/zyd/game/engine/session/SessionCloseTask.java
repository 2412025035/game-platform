package com.zyd.game.engine.session;

/**
 * 会话关闭任务，封装待关闭的会话实例和关闭原因。
 */
class SessionCloseTask {

	public final SessionImpl sessionImpl;
	public final String reason;

	public SessionCloseTask(SessionImpl sessionImpl, String reason) {
		this.sessionImpl = sessionImpl;
		this.reason = reason;
	}

}