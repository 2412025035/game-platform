package com.zyd.game.engine.message.benchmark;

import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.api.message.Response;
import io.netty.buffer.ByteBuf;

public class BenchmarkResponse extends Response {
	private byte[] data;

	protected BenchmarkResponse() {
	}

	public void setData(byte[] data) {
		if (data == null) {
			this.data = new byte[0];
		} else {
			this.data = data;
		}
	}

	@Override
	public byte getMessageType() {
		return MessageTypes.BENCH_MARK;
	}

	@Override
	protected int estimateDataLength() {
		return 4 + data.length;
	}

	@Override
	protected void writeTo(ByteBuf output) {
		output.writeInt(data.length);
		output.writeBytes(data, 0, data.length);
	}

	@Override
	public String toString() {
		StringBuilder builder = new StringBuilder();
		builder.append("BenchmarkResponse[data=");
		builder.append(new String(data));
		builder.append("]");
		return builder.toString();
	}

}
