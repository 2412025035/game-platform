package com.zyd.game.engine.message.cmd;
import com.zyd.game.engine.api.message.cmd.CmdPayloadFormat;

import com.zyd.game.engine.api.buffer.MyByteBuffer;

/**
 * {@link AbstractCmdPbWithoutSeqRequest} 的可实例化形态：绑定帧格式，载荷格式由构造参数给定。
 * <p>
 * 只有 {@link CmdPbCodecs} 会创建它。
 */
final class CmdPbWithoutSeqRequest extends AbstractCmdPbWithoutSeqRequest {

	CmdPbWithoutSeqRequest(MyByteBuffer input, CmdPayloadFormat format) {
		super(input, format);
	}

}
