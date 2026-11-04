package com.zyd.game.engine.message.cmd;
import com.zyd.game.engine.api.message.cmd.CmdWireMode;
import com.zyd.game.engine.api.message.cmd.CmdPayloadFormat;

/**
 * 带序号 Protobuf 扩展响应：绑定帧格式 {@link CmdWireMode#WITH_SEQ}，载荷格式由构造参数给定。
 * <p>
 * 只有 {@link CmdPbCodecs} 会创建它。
 */
final class CmdPbWithSeqResponse extends AbstractCmdPbResponse {

	CmdPbWithSeqResponse(CmdPayloadFormat format) {
		super(format);
	}

	@Override
	protected CmdWireMode wireMode() {
		return CmdWireMode.WITH_SEQ;
	}

}
