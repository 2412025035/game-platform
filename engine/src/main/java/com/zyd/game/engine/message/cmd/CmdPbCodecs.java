package com.zyd.game.engine.message.cmd;
import com.zyd.game.engine.api.message.cmd.CmdWireMode;
import com.zyd.game.engine.api.message.cmd.CmdPayloadFormat;
import com.zyd.game.engine.api.message.cmd.CmdPbResponse;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.MessageCreator;

/**
 * {@code (帧格式, 载荷格式) → 具体实现} 的<b>唯一</b>映射点。
 * <p>
 * 4 种线格式组合的实现类（2 个请求 + 2 个响应）只在这里被 new 出来。
 * 上一版的结构是"每个组合一个 From/To 类 + 每个帧格式一个 Creator 类"，
 * 于是新增一种帧格式要动 4 个类、新增一种载荷格式要动 4 个类，且"哪两个类该配对"
 * 只存在于 Creator 里的 new 语句中（漏改一处会编译通过、运行期行为错）。
 * 现在配对关系集中在这里，编译期就能看出来。
 *
 * @see CmdWireMode
 * @see CmdPayloadFormat
 * @see CmdPbWithSeqMessageCreator
 * @see CmdPbWithoutSeqMessageCreator
 */
final class CmdPbCodecs {

	private CmdPbCodecs() {
	}

	/** 带序号帧的编解码器。 */
	static MessageCreator<AbstractCmdPbWithSeqRequest, CmdPbResponse> withSeq(CmdPayloadFormat format) {
		return new MessageCreator<AbstractCmdPbWithSeqRequest, CmdPbResponse>() {
			@Override
			public AbstractCmdPbWithSeqRequest createReq(MyByteBuffer byteBuffer) {
				return new CmdPbWithSeqRequest(byteBuffer, format);
			}

			@Override
			public CmdPbResponse createResp() {
				return new CmdPbWithSeqResponse(format);
			}
		};
	}

	/** 不带序号帧的编解码器。 */
	static MessageCreator<AbstractCmdPbWithoutSeqRequest, CmdPbResponse> withoutSeq(CmdPayloadFormat format) {
		return new MessageCreator<AbstractCmdPbWithoutSeqRequest, CmdPbResponse>() {
			@Override
			public AbstractCmdPbWithoutSeqRequest createReq(MyByteBuffer byteBuffer) {
				return new CmdPbWithoutSeqRequest(byteBuffer, format);
			}

			@Override
			public CmdPbResponse createResp() {
				return new CmdPbWithoutSeqResponse(format);
			}
		};
	}

}
