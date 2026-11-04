package com.zyd.game.engine.message.cmd;
import com.zyd.game.engine.api.message.cmd.CmdWireMode;
import com.zyd.game.engine.api.message.cmd.CmdPayloadFormat;
import com.zyd.game.engine.api.message.cmd.CmdPbResponse;

import java.io.IOException;
import java.io.UncheckedIOException;

import com.zyd.game.protobuf.support.Message;
import com.zyd.game.engine.api.message.Response;
import com.zyd.game.engine.api.buffer.MyByteBuffer;

import io.netty.buffer.ByteBuf;

/**
 * 扩展 Protobuf 响应的<b>唯一</b>组帧实现。
 * <p>
 * 帧布局（写入顺序）：
 * <pre>
 *   WITH_SEQ    : [4字节序号][cmd: 长度前缀 + UTF-8][载荷字节]
 *   WITHOUT_SEQ : [cmd: 长度前缀 + UTF-8][载荷字节]
 * </pre>
 * 外层还由 {@link Response#getData(int)} 补上 {@code [4字节总长][1字节类型]} 头，
 * 其中"总长"靠本类的 {@link #estimateDataLength()} 算出来 —— 所以<b>长度算法与写出算法必须成对</b>：
 * 两者只要有一处不一致，帧要么被截断、要么把后面的字节吃掉。
 * 上一版这两个方法分散在 4 个类里（PB 版用 {@code getSerializedSize()}、JSON 版用 {@code bytes.length}），
 * 现在它们与写出逻辑在同一个类里，改一个必然会看到另一个。
 * <p>
 * <b>序号当前恒写 0</b>：下行序号与上行序号没有配对关系（见 {@code CmdPbWithSeqMessageHandler} 的说明），
 * 这里保持原行为，不要顺手改成回写请求的 seq —— 对端按"恒 0"实现的。
 */
public abstract class AbstractCmdPbResponse extends CmdPbResponse {

	private final CmdPayloadFormat format;
	private String cmd;
	private CmdPayloadFormat.EncodedPayload payload;

	protected AbstractCmdPbResponse(CmdPayloadFormat format) {
		this.format = format;
	}

	@Override
	public final void setContent(String cmd, Message msg) {
		this.cmd = cmd;
		this.payload = format.encode(CmdPbMessageMapping.newResponseFrom(cmd, msg));
	}

	@Override
	public final String getCmd() {
		return cmd;
	}

	@Override
	public final byte getMessageType() {
		return wireMode().messageType();
	}

	@Override
	protected final int estimateDataLength() {
		return payload.length()
				+ (wireMode().hasSeq() ? format.seqFieldLength() : 0)
				+ MyByteBuffer.estimatePrefixedStringSize(format.cmdPrefixLength(), cmd);
	}

	@Override
	protected final void writeTo(ByteBuf output) {
		if (wireMode().hasSeq()) {
			output.writeInt(0);// 暂时序号默认恒为0
		}
		MyByteBuffer.putPrefixedString(output, cmd, format.cmdPrefixLength());
		try {
			payload.writeTo(MyByteBuffer.toOutputStream(output));
		} catch (IOException e) {
			// 必须让失败可见：这里写出到的是已经按 estimateDataLength() 分配好的缓冲区，
			// 少写字节会让"总长"与内容不符，对端会一直等剩下的字节（表现为连接卡住而不是报错）。
			throw new UncheckedIOException("写出扩展响应载荷失败: " + this, e);
		}
	}

	@Override
	public final String toString() {
		StringBuilder builder = new StringBuilder();
		builder.append(getClass().getSimpleName());
		builder.append("[cmd=");
		builder.append(cmd);
		builder.append(", msg=");
		builder.append(payload == null ? "null" : payload.describe());
		builder.append("]");
		return builder.toString();
	}

	/** 本响应采用的帧格式（由具体子类固定）。 */
	protected abstract CmdWireMode wireMode();

}
