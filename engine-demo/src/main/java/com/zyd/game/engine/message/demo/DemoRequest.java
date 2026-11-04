package com.zyd.game.engine.message.demo;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.api.message.Request;

public class DemoRequest extends Request {

	public final long[] times;

	public DemoRequest(MyByteBuffer input) {
		super();
		int length = input.getInt();
		times = new long[length];
		for (int i = 0; i < times.length; i++) {
			times[i] = input.getLong();
		}
	}

	@Override
	public byte getMessageType() {
		return MessageTypes.DEMO;
	}

}
