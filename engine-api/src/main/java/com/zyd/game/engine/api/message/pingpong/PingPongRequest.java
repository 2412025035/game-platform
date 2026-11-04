package com.zyd.game.engine.api.message.pingpong;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.api.message.Request;

public abstract class PingPongRequest extends Request {
	protected MyByteBuffer inputBuffer;

	public void setInputBuffer(MyByteBuffer inputBuffer) {
		this.inputBuffer = inputBuffer;
	}

	@Override
	public final byte getMessageType() {
		return MessageTypes.PING_PONG;
	}

	public abstract void clear();

	public abstract boolean existsClientTimestamp();

	public abstract double getClientTimestamp();
}
