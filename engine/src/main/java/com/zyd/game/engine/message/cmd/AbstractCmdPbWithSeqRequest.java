package com.zyd.game.engine.message.cmd;
import com.zyd.game.engine.api.message.cmd.CmdWireMode;
import com.zyd.game.engine.api.message.cmd.CmdPayloadFormat;

import com.zyd.game.engine.api.buffer.MyByteBuffer;

/**
 * 带序号 Protobuf 扩展请求（读侧类型）。
 * <p>
 * 帧格式 {@code [4字节序号][cmd][载荷]}；它同时是 {@code CmdPbWithSeqMessageHandler}
 * 的泛型参数，也是 {@code CmdPbRequestListener} 拿到的请求类型。
 * <p>
 * <b>为什么它是抽象类而不是直接用 {@link AbstractCmdPbRequest}</b>：
 * "带序号"这件事必须在<b>类型</b>上体现 —— 处理器里 {@code request.getSeq()} 只有在
 * 这个类型上才存在，无序号帧的请求类型上根本没有这个方法，写错就编译不过。
 * 载荷格式（PB/JSON）则不必有类型：它不影响处理器怎么写业务，只影响构造参数。
 */
public abstract class AbstractCmdPbWithSeqRequest extends AbstractCmdPbRequest {

	protected AbstractCmdPbWithSeqRequest(MyByteBuffer input, CmdPayloadFormat format) {
		super(input, CmdWireMode.WITH_SEQ, format);
	}

	/** 客户端在帧头报的请求序号。 */
	public final int getSeq() {
		return seq();
	}

}
