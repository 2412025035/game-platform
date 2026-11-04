package com.zyd.game.engine.api.message.cmd;

import com.zyd.game.engine.api.message.MessageTypes;

/**
 * 扩展 Protobuf 消息的<b>帧格式</b>轴：帧内是否带请求序号。
 * <p>
 * 与 {@link CmdPayloadFormat}（载荷格式轴）正交，两者组合出 4 种线格式。
 * <p>
 * <b>我为什么把这件事单独抽出来</b>：它同时决定了三件事 ——
 * 消息类型字节（客户端据此选处理器）、请求帧里要不要先读 4 个字节、
 * 响应帧里要不要先写 4 个字节。这三件事过去散落在 4 个「From」/「To」类里，
 * 改一处漏一处就会得到「消息类型对了但帧错位」这种极难查的组合。
 * 现在只有这里一个定义点。
 * <p>
 * <b>序号字段的宽度不在本枚举里</b>：它随载荷格式走
 * （{@code ConfigConst.CMD_PB_MESSAGE_SEQ_FIELD_LENGTH} 与
 * {@code CMD_JSON_MESSAGE_SEQ_FIELD_LENGTH}），见 {@link CmdPayloadFormat#seqFieldLength()}。
 * 我这样分是因为「要不要序号」和「序号占几个字节」是两个独立的部署决策。
 *
 * @see CmdPayloadFormat
 */
public enum CmdWireMode {

	/**
	 * 帧内带 4 字节序号。请求格式：{@code [4字节序号][cmd字符串][载荷]}。
	 * <p>
	 * 注意：序号的实际用途目前<b>没有生效</b>（生成器恒返回 0），详见
	 * {@code CmdPbWithSeqMessageHandler} 的类注释 —— 但帧格式是线上契约，我因此没有删掉它：
	 * 删掉之后老客户端按带序号的帧发过来，服务端会把它读成 cmd 的一部分，报错点离真相很远。
	 */
	WITH_SEQ(MessageTypes.EXTENSION_PROTOBUF_WITH_SEQ),

	/**
	 * 帧内不带序号。我保留这条路径是因为它是"最省 4 字节"的线上格式，老客户端仍在用。
	 */
	WITHOUT_SEQ(MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ);

	private final byte messageType;

	CmdWireMode(byte messageType) {
		this.messageType = messageType;
	}

	/** 协议消息类型字节。我把它绑在枚举上，是为了让"选帧格式"与"选处理器"不会各写一遍。 */
	public byte messageType() {
		return messageType;
	}

	/** 帧内是否有 4 字节序号。我让读侧只问这一个方法，而不是自己比对枚举。 */
	public boolean hasSeq() {
		return this == WITH_SEQ;
	}

}