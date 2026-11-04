package com.zyd.game.engine.message.cmd;
import com.zyd.game.engine.api.message.cmd.CmdPayloadFormat;

import com.zyd.game.engine.api.buffer.MyByteBuffer;

/**
 * {@link AbstractCmdPbWithSeqRequest} 的可实例化形态：绑定帧格式，载荷格式由构造参数给定。
 * <p>
 * 只有 {@link CmdPbCodecs} 会创建它；把"基类保持抽象"与"具体实现可实例化"分开，
 * 是为了让类型名（{@code Abstract...}）与"能不能 new"一致 —— 否则
 * {@code new AbstractCmdPbWithSeqRequest(...)} 这种写法会误导后来者以为可以随便继承。
 */
final class CmdPbWithSeqRequest extends AbstractCmdPbWithSeqRequest {

	CmdPbWithSeqRequest(MyByteBuffer input, CmdPayloadFormat format) {
		super(input, format);
	}

}
