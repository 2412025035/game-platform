package com.zyd.game.engine.api.session;

/**
 * 会话关闭事件。我在里面带上 {@code reason}：只有"关了"这一个事实，排查时不够用。
 */
public class SessionCloseEvent extends SessionCommonEvent {

	public final String reason;

	public SessionCloseEvent(Session session, String reason) {
		super(session);
		this.reason = reason;
	}

}