package com.zyd.game.engine.api.message.admin;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.api.message.Response;
import io.netty.buffer.ByteBuf;

/** 管理员响应消息。我把 resultCode 与描述一起读，因为它们在同一条响应里成对出现。 */
public class AdminResponse extends Response {

	private int resultCode;
	private String resultDescription;

	/**
	 * 我把构造器放宽到 {@code public}：创建方 {@code AdminMessageCreator} 在 engine 运行时模块（不同包、不同模块），
	 * 包内可见的构造器它访问不到 —— 这是拆模块的必然结果。
	 */
	public AdminResponse() {
		super();
	}

	public AdminResponse setResultCode(int resultCode) {
		this.resultCode = resultCode;
		return this;
	}

	public AdminResponse setResultDescription(String resultDescription) {
		this.resultDescription = resultDescription;
		return this;
	}

	@Override
	public byte getMessageType() {
		return MessageTypes.ADMIN;
	}

    @Override
    protected int estimateDataLength() {
        return 4 + MyByteBuffer.estimatePrefixedStringSize(4, resultDescription);
    }

	@Override
    protected void writeTo(ByteBuf output) {
        output.writeInt(resultCode);
        MyByteBuffer.putPrefixedString(output, resultDescription, 4);
	}

	@Override
	public String toString() {
		StringBuilder builder = new StringBuilder();
		builder.append("AdminResponse[resultCode=");
		builder.append(resultCode);
		builder.append(", resultDescription=");
		builder.append(resultDescription);
		builder.append("]");
		return builder.toString();
	}

}