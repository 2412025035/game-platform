package com.zyd.game.engine.api.extension.request;

import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.extension.request.pb.CmdPbRequestListener;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.message.cmd.CmdRequest;

/**
 * 扩展请求监听器接口。我把"一个 cmd 一个监听器"定为契约，分发器只按 cmd 查表。
 * <p>
 * 每个监听器绑定一个命令字(cmd)，当收到匹配的请求时被运行时的 {@code CmdRequestDispatcher} 回调。
 * 实现类通过反射调用业务 Extension 上标注了 {@link ListenCmdPbRequest} 等注解的方法。
 *
 * @see CmdPbRequestListener
 */
public interface CmdRequestListener {
	
	public Object getCmd();

	public void notify(CmdRequest request, Session recipient) throws Throwable;

}