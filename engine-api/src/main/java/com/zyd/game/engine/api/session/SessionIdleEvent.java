package com.zyd.game.engine.api.session;

/**
 * 会话空闲事件。我把它做成"周期触发"而不是"一次超时即踢"：业务可以自己决定容忍多久。
 */
public class SessionIdleEvent extends SessionCommonEvent {

	public SessionIdleEvent(Session session) {
		super(session);
	}

}