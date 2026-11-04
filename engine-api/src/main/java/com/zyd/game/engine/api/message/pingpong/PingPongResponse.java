package com.zyd.game.engine.api.message.pingpong;

import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.api.message.Response;

public abstract class PingPongResponse extends Response {

	public abstract void clear();

	public abstract void setClientTimestamp(double clientTimestamp);

	public abstract void setServerTimestamp(double serverTimestamp);

	@Override
	public final byte getMessageType() {
		return MessageTypes.PING_PONG;
	}

}
