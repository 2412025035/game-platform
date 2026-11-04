package com.zyd.game.engine.api.session;

/**
 * 管理员请求事件。我在里面带 user / cmd / args，好让订阅者不必再解析一遍原始报文。
 */
public class AdminRequestEvent extends SessionCommonEvent {

	public final String user;
	public final String cmd;
	public final String[] cmdArgs;

	public AdminRequestEvent(Session session, String user, String cmd, String[] cmdArgs) {
		super(session);
		this.user = user;
		this.cmd = cmd;
		this.cmdArgs = cmdArgs;
	}

}