package com.zyd.game.engine.demo.handler;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.handler.MessageHandlerBase;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.message.MessageCreator;
import com.zyd.game.engine.message.demo.DemoMessageCreator;
import com.zyd.game.engine.message.demo.DemoRequest;
import com.zyd.game.engine.message.demo.DemoResponse;

import java.util.Arrays;

class DemoMessageHandler extends MessageHandlerBase<DemoRequest, DemoResponse> {

	protected DemoMessageHandler(byte type, boolean isProtobufInput, GameServerEngine server) {
		super(type, isProtobufInput, server);
	}

	@Override
	public void start() throws Throwable {
	}

	@Override
	public void shutdown() {
	}

	@Override
	protected MessageCreator<DemoRequest, DemoResponse> newRequestMessageConverter(byte type, boolean isProtobufInput, ServerContext server) {
		return new DemoMessageCreator(isProtobufInput);
	}

	@Override
	public void _handleRequest(DemoRequest request, Session recipient, int inByteNum) {
		long[] times1 = request.times;
		final long[] times2 = Arrays.copyOf(times1, times1.length + 1);
		times2[times2.length - 1] = System.currentTimeMillis();
		System.out.println(Arrays.toString(times2));
		DemoResponse response = this.messageCreator.createResp();
		response.setTimes(times2);
		server.sendResponse(response, recipient);
	}

}