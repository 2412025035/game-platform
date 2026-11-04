package com.zyd.game.engine.message.cmd;
import com.zyd.game.engine.api.message.cmd.CmdWireMode;
import com.zyd.game.engine.api.message.cmd.CmdPayloadFormat;

import com.zyd.game.engine.api.buffer.MyByteBuffer;

/**
 * 不带序号 Protobuf 扩展请求（读侧类型）。
 * <p>
 * 帧格式 {@code [cmd][载荷]}，没有序号字段。
 * <p>
 * <b>为什么不复用一个类型</b>：见 {@link AbstractCmdPbWithSeqRequest} ——
 * "带不带序号"要在类型上区分，这样"在无序号帧上读序号"就编译不过；
 * 而载荷格式（PB/JSON）只是构造参数，不影响业务代码。
 */
public abstract class AbstractCmdPbWithoutSeqRequest extends AbstractCmdPbRequest {

	protected AbstractCmdPbWithoutSeqRequest(MyByteBuffer input, CmdPayloadFormat format) {
		super(input, CmdWireMode.WITHOUT_SEQ, format);
	}

}
