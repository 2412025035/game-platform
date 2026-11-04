package com.zyd.game.engine.api.message.cmd;

import com.zyd.game.engine.api.message.Response;

/**
 * 扩展响应消息基类。我在 {@link Response} 之上加 cmd：客户端要靠它把响应配回请求。
 *
 * @see CmdPbResponse
 */
public abstract class CmdResponse extends Response {
	public CmdResponse() {
		super();
	}

	abstract public Object getCmd();
}