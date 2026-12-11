package com.zyd.game.engine.handler.cmd;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.extension.request.CmdRequestDispatcher;
import com.zyd.game.engine.api.extension.request.CmdRequestType;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.SessionCloseReason;
import com.zyd.game.engine.api.session.MsgSeqGenerator;
import com.zyd.game.engine.api.message.MessageCreator;
import com.zyd.game.engine.message.cmd.AbstractCmdPbWithSeqRequest;
import com.zyd.game.engine.api.message.cmd.CmdPbResponse;
import com.zyd.game.engine.message.cmd.CmdPbWithSeqMessageCreator;
import com.zyd.game.engine.handler.ProtoResourceLoadState;
import com.zyd.game.engine.api.session.SessionIdentifier;
import java.util.function.Consumer;

/**
 * 带序号Protobuf扩展消息处理器，处理带请求序号的Protobuf业务消息。
 * <p>
 * 请求格式：[4字节序号][cmd字符串][protobuf字节流]
 * <p>
 * 序号的设计意图是识别"拷贝包/重放"：服务端与客户端共享一串伪随机序号，
 * 每收一条请求推进一格并比对。但<b>默认配置下该防护并未生效</b> ——
 * 默认生成器 {@code DefaultMsgSeqGenerator} 恒返回 0，且
 * {@code Session#setRqstSeqGenerator} 在本模块内零调用（详见 {@link MsgSeqGenerator}）。
 * 实际行为因此是"客户端报的 seq 必须等于 0，否则关会话"。
 * <p>
 * 另外，响应序号与请求序号<b>没有配对关系</b>：下行序号在
 * {@code AbstractCmdPbResponse} 里写死为 0，{@code Session#nextRspnSeq()} 无任何调用方。
 * <p>
 * 处理流程：
 * <ol>
 *   <li>取会话当前期望的序号（默认恒 0）与请求里的序号比对</li>
 *   <li>不一致则关闭会话（默认配置下拦的是"发了非 0 序号"，而不是重放）</li>
 *   <li>一致则委托给 {@link CmdRequestDispatcher} 分发到具体的业务处理器</li>
 * </ol>
 * <p>
 * 启动时加载 Protobuf 描述符和映射文件，支持热重载
 * （路径的读取与校验都在基类 {@link CmdPbMessageHandler} 里，见那里的说明）。
 *
 * @see MsgSeqGenerator
 * @see CmdPbWithoutSeqMessageHandler
 * @see CmdPbMessageHandler
 * @see CmdRequestDispatcher
 */
public class CmdPbWithSeqMessageHandler extends CmdPbMessageHandler<AbstractCmdPbWithSeqRequest, CmdPbResponse> {

	private final CmdRequestDispatcher requestDispatcher;

	/**
	 * 反射入口：{@link com.zyd.game.engine.handler.MessageHandlerFactory} 按 {@code (byte, boolean, GameServerEngine)}
	 * 精确查找构造器，<b>这个签名不能改</b>。它只负责「从引擎上取能力」，然后委托给下面。
	 */
	protected CmdPbWithSeqMessageHandler(byte type, boolean isProtobufInput, GameServerEngine server) {
		this(type, isProtobufInput, server,
			server.getExtensionManager().getRequestDispatcher(CmdRequestType.PROTOBUF),
			server.protoResourceLoadState(),
			session -> server.getTransportManager().closeSessionAsyn(session, SessionCloseReason.ILLEGAL_REQUEST, 0));
	}

	/**
	 * 真正的构造实现：不碰引擎 —— 分发器、proto 批次状态、关非法会话动作都由参数显式注入。
	 */
	CmdPbWithSeqMessageHandler(byte type, boolean isProtobufInput, ServerContext server,
		CmdRequestDispatcher requestDispatcher, ProtoResourceLoadState protoResourceLoadState,
		Consumer<SessionIdentifier> closeIllegalSession) {
		super(type, isProtobufInput, server, protoResourceLoadState, closeIllegalSession);
		this.requestDispatcher = requestDispatcher;
	}

	@Override
	protected MessageCreator<AbstractCmdPbWithSeqRequest, CmdPbResponse> newRequestMessageConverter(byte type, boolean isProtobufInput, ServerContext server) {
		return new CmdPbWithSeqMessageCreator(isProtobufInput);
	}

	@Override
	public void _handleRequest(AbstractCmdPbWithSeqRequest request, Session recipient, int inByteNum) {
		//serverSeq 是"服务端认为这个会话下一条应该收到的请求序号"——名字有误导性，它不是"服务端自己的序号"，而是服务端期望客户端发来的序号。
		// 默认生成器恒返回 0：这一步实际是"客户端必须发 0"，不是乱序/重放检测（详见类注释）
		int serverSeq = recipient.nextRqstSeq();
		if (serverSeq != request.getSeq()) {
			EngineLogger.defaultLog.warn("<CmdPbWithSeqRequestHandler> request seq different! serverSeq={}, clientSeq={}, session={}", serverSeq, request.getSeq(), recipient);
			closeIllegalSession.accept(recipient);
			return;
		}
		requestDispatcher.dispatch(request, recipient, inByteNum);
	}
}
