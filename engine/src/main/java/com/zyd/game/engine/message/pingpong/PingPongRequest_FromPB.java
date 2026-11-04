package com.zyd.game.engine.message.pingpong;
import com.zyd.game.engine.api.message.pingpong.PingPongRequest;

class PingPongRequest_FromPB extends PingPongRequest {

	public void clear() {
		super.setInputBuffer(null);
	}

	@Override
	public boolean existsClientTimestamp() {
		return inputBuffer.remaining() >= Long.BYTES;
	}

	@Override
	public double getClientTimestamp() {
		return inputBuffer.getDouble();
	}

}
