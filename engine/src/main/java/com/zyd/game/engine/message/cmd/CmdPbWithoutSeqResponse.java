package com.zyd.game.engine.message.cmd;
import com.zyd.game.engine.api.message.cmd.CmdWireMode;
import com.zyd.game.engine.api.message.cmd.CmdPayloadFormat;

/**
 * 不带序号 Protobuf 扩展响应：绑定帧格式 {@link CmdWireMode#WITHOUT_SEQ}，载荷格式由构造参数给定。
 * <p>
 * 只有 {@link CmdPbCodecs} 会创建它。
 */
final class CmdPbWithoutSeqResponse extends AbstractCmdPbResponse {

	CmdPbWithoutSeqResponse(CmdPayloadFormat format) {
		super(format);
	}

	@Override
	protected CmdWireMode wireMode() {
		return CmdWireMode.WITHOUT_SEQ;
	}

}
