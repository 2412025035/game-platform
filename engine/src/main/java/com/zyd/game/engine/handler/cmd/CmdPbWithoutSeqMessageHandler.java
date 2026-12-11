package com.zyd.game.engine.handler.cmd;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.extension.request.CmdRequestDispatcher;
import com.zyd.game.engine.api.extension.request.CmdRequestType;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.message.MessageCreator;
import com.zyd.game.engine.message.cmd.AbstractCmdPbWithoutSeqRequest;
import com.zyd.game.engine.api.message.cmd.CmdPbResponse;
import com.zyd.game.engine.message.cmd.CmdPbWithoutSeqMessageCreator;
import com.zyd.game.engine.handler.ProtoResourceLoadState;
import com.zyd.game.engine.api.session.SessionCloseReason;
import com.zyd.game.engine.api.session.SessionIdentifier;
import java.util.function.Consumer;

/**
 * 无序号Protobuf扩展消息处理器，处理不带请求序号的Protobuf业务消息。
 * <p>
 * 请求格式：[cmd字符串][protobuf字节流]（无序号字段）
 * <p>
 * 处理流程：反序列化请求 → 通过 {@link CmdRequestDispatcher} 分发到对应的监听器 → 异步执行业务逻辑。
 * <p>
 * 启动时从配置路径加载Protobuf描述符和映射文件，用于动态消息反序列化
 * （路径的读取与校验都在基类 {@link CmdPbMessageHandler} 里，见那里的说明）。
 * 与 {@link CmdPbWithSeqMessageHandler} 不同，此处理器不校验消息序号，
 * 适用于对消息顺序不敏感的场景（如HTTP短连接模拟）。
 *
 * @see CmdPbWithSeqMessageHandler
 * @see CmdPbMessageHandler
 * @see CmdRequestDispatcher
 */
public class CmdPbWithoutSeqMessageHandler extends CmdPbMessageHandler<AbstractCmdPbWithoutSeqRequest, CmdPbResponse> {

	private final CmdRequestDispatcher requestDispatcher;

	/**
	 * 反射入口：{@link com.zyd.game.engine.handler.MessageHandlerFactory} 按 {@code (byte, boolean, GameServerEngine)}
	 * 精确查找构造器，<b>这个签名不能改</b>。它只负责「从引擎上取能力」，然后委托给下面。
	 */
	protected CmdPbWithoutSeqMessageHandler(byte type, boolean isProtobufInput, GameServerEngine server) {
		this(type, isProtobufInput, server,
			server.getExtensionManager().getRequestDispatcher(CmdRequestType.PROTOBUF),
			server.protoResourceLoadState(),
			session -> server.getTransportManager().closeSessionAsyn(session, SessionCloseReason.ILLEGAL_REQUEST, 0));
	}

	/**
	 * 真正的构造实现：不碰引擎 —— 分发器、proto 批次状态、关非法会话动作都由参数显式注入。
	 */
	CmdPbWithoutSeqMessageHandler(byte type, boolean isProtobufInput, ServerContext server,
		CmdRequestDispatcher requestDispatcher, ProtoResourceLoadState protoResourceLoadState,
		Consumer<SessionIdentifier> closeIllegalSession) {
		super(type, isProtobufInput, server, protoResourceLoadState, closeIllegalSession);
		this.requestDispatcher = requestDispatcher;
	}

	@Override
	protected MessageCreator<AbstractCmdPbWithoutSeqRequest, CmdPbResponse> newRequestMessageConverter(byte type, boolean isProtobufInput, ServerContext server) {
		return new CmdPbWithoutSeqMessageCreator(isProtobufInput);
	}

	@Override
	public void _handleRequest(AbstractCmdPbWithoutSeqRequest request, Session recipient, int inByteNum) {
		requestDispatcher.dispatch(request, recipient, inByteNum);
	}
}
