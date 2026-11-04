package com.zyd.game.engine.message.demo;

import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.api.message.Response;
import io.netty.buffer.ByteBuf;

import java.util.Arrays;

public class DemoResponse extends Response {

	private long[] times;

	public DemoResponse() {
		super();
	}

	public DemoResponse setTimes(long[] times) {
		this.times = times;
		return this;
	}
	
	@Override
	public byte getMessageType() {
		return MessageTypes.DEMO;
	}
	
	@Override
	protected int estimateDataLength() {
		return 4 + (times.length + 1) * 8;
	}

	@Override
    protected void writeTo(ByteBuf output) {
		long[] _times = Arrays.copyOf(times, times.length + 1);
		_times[_times.length - 1] = System.currentTimeMillis();
		System.out.println(Arrays.toString(_times));
        output.writeInt(_times.length);
		for (long value : _times) {
            output.writeLong(value);
		}
	}

	@Override
	public String toString() {
		StringBuilder builder = new StringBuilder();
		builder.append("DemoResponse[times=");
		builder.append(Arrays.toString(times));
		builder.append("]");
		return builder.toString();
	}

}
