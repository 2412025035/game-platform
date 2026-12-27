package com.zyd.game.engine.message.pingpong;
import com.zyd.game.engine.api.message.pingpong.PingPongResponse;

import io.netty.buffer.ByteBuf;

class PingPongResponse_ToPB extends PingPongResponse {

	private boolean hasExtraData = false;
	// 因为客户端lua选用的类库不支持long类型（不同平台对long类型的长度申明不同），所以此处使用double
	private double clientTimestamp = 0;
	private double serverTimestamp = 0;

	public PingPongResponse_ToPB() {
		super();
	}

	@Override
	public void clear() {
		this.hasExtraData = false;
		this.clientTimestamp = 0;
		this.serverTimestamp = 0;
	}

	@Override
	public void setClientTimestamp(double clientTimestamp) {
		this.hasExtraData = true;
		this.clientTimestamp = clientTimestamp;
	}

	@Override
	public void setServerTimestamp(double serverTimestamp) {
		this.hasExtraData = true;
		this.serverTimestamp = serverTimestamp;
	}

	@Override
	protected int estimateDataLength() {
		if (!hasExtraData) {
			return 0;
		}
		return Double.BYTES + Double.BYTES;
	}

	@Override
	protected void writeTo(ByteBuf output) {
		if (!hasExtraData) {
			return;
		}
		output.writeDouble(clientTimestamp);
		output.writeDouble(serverTimestamp);
	}

}
