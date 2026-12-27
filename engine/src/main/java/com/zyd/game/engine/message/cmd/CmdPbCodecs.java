package com.zyd.game.engine.message.cmd;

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
 * <p>
 * 每种 (帧格式, 载荷格式) 对应一个具名单例，避免每次构造 {@code MessageCreator} 时
 * 多分配一个匿名类实例（处理器装配期只调用一次，但单例也消除了不必要的对象）。
 *
 * @see com.zyd.game.engine.api.message.cmd.CmdWireMode
 * @see CmdPayloadFormat
 * @see CmdPbWithSeqMessageCreator
 * @see CmdPbWithoutSeqMessageCreator
 */
final class CmdPbCodecs {

	private CmdPbCodecs() {
	}

	/** 带序号帧、载荷格式固定的编解码器单例。 */
	private static final class WithSeq implements MessageCreator<AbstractCmdPbWithSeqRequest, CmdPbResponse> {
		private final CmdPayloadFormat format;

		private WithSeq(CmdPayloadFormat format) {
			this.format = format;
		}

		@Override
		public AbstractCmdPbWithSeqRequest createReq(MyByteBuffer byteBuffer) {
			return new CmdPbWithSeqRequest(byteBuffer, format);
		}

		@Override
		public CmdPbResponse createResp() {
			return new CmdPbWithSeqResponse(format);
		}
	}

	/** 不带序号帧、载荷格式固定的编解码器单例。 */
	private static final class WithoutSeq implements MessageCreator<AbstractCmdPbWithoutSeqRequest, CmdPbResponse> {
		private final CmdPayloadFormat format;

		private WithoutSeq(CmdPayloadFormat format) {
			this.format = format;
		}

		@Override
		public AbstractCmdPbWithoutSeqRequest createReq(MyByteBuffer byteBuffer) {
			return new CmdPbWithoutSeqRequest(byteBuffer, format);
		}

		@Override
		public CmdPbResponse createResp() {
			return new CmdPbWithoutSeqResponse(format);
		}
	}

	private static final WithSeq WITH_SEQ_PB = new WithSeq(CmdPayloadFormat.PROTOBUF);
	private static final WithSeq WITH_SEQ_JSON = new WithSeq(CmdPayloadFormat.JSON);
	private static final WithoutSeq WITHOUT_SEQ_PB = new WithoutSeq(CmdPayloadFormat.PROTOBUF);
	private static final WithoutSeq WITHOUT_SEQ_JSON = new WithoutSeq(CmdPayloadFormat.JSON);

	/** 带序号帧的编解码器。 */
	static MessageCreator<AbstractCmdPbWithSeqRequest, CmdPbResponse> withSeq(CmdPayloadFormat format) {
		return switch (format) {
			case PROTOBUF -> WITH_SEQ_PB;
			case JSON -> WITH_SEQ_JSON;
		};
	}

	/** 不带序号帧的编解码器。 */
	static MessageCreator<AbstractCmdPbWithoutSeqRequest, CmdPbResponse> withoutSeq(CmdPayloadFormat format) {
		return switch (format) {
			case PROTOBUF -> WITHOUT_SEQ_PB;
			case JSON -> WITHOUT_SEQ_JSON;
		};
	}

}
