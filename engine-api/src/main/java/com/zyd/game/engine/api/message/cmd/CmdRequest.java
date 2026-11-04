package com.zyd.game.engine.api.message.cmd;

import com.zyd.game.engine.api.message.Request;

/**
 * 扩展请求消息基类。我在 {@link Request} 之上加 cmd，因为扩展消息靠它路由到监听器。
 * <p>
 * cmd 用于路由到对应的 {@code com.zyd.game.engine.api.extension.request.CmdRequestListener}（在 engine 运行时模块）。
 *
 * @see CmdPbRequest
 */
public abstract class CmdRequest extends Request {

	public CmdRequest() {
		super();
	}

	abstract public Object getCmd();
}