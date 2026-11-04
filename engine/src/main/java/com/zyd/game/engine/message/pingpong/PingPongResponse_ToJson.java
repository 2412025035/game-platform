package com.zyd.game.engine.message.pingpong;
import com.zyd.game.engine.api.message.pingpong.PingPongResponse;

import com.google.gson.JsonObject;
import io.netty.buffer.ByteBuf;

class PingPongResponse_ToJson extends PingPongResponse {

	private boolean hasExtraData = false;
	// 因为客户端lua选用的类库不支持long类型（不同平台对long类型的长度申明不同），所以此处使用double
	private double clientTimestamp = 0;
	private double serverTimestamp = 0;
	private byte[] jsonBytes = null;

	public PingPongResponse_ToJson() {
		super();
	}

	@Override
	public void clear() {
		this.hasExtraData = false;
		this.clientTimestamp = 0;
		this.serverTimestamp = 0;
		this.jsonBytes = null;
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
		if (!this.hasExtraData) {
			return Constant.EMPTY_JSON_STRING_BYTES.length;
		}
		if (this.jsonBytes == null) {
			this.jsonBytes = Constant.constructJsonBytes(this.clientTimestamp, this.serverTimestamp);
		}
		return this.jsonBytes.length;
	}

	@Override
	protected void writeTo(ByteBuf output) {
		if (!hasExtraData) {
			output.writeBytes(Constant.EMPTY_JSON_STRING_BYTES);
			return;
		}
		output.writeBytes(this.jsonBytes);
	}
}
