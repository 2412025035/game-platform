package com.zyd.game.engine.api.session;

/**
 * 会话公共事件基类。我让所有会话事件都携带 Session，订阅者不必再按 id 反查。
 *
 * @see SessionCloseEvent
 * @see SessionIdleEvent
 * @see AdminRequestEvent
 */
public abstract class SessionCommonEvent {

	public final Session session;

	public SessionCommonEvent(Session session) {
		this.session = session;
	}

}