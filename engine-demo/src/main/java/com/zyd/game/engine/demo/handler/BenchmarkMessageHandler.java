package com.zyd.game.engine.demo.handler;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.handler.MessageHandlerBase;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.message.MessageCreator;
import com.zyd.game.engine.message.benchmark.BenchmarkMessageCreator;
import com.zyd.game.engine.message.benchmark.BenchmarkRequest;
import com.zyd.game.engine.message.benchmark.BenchmarkResponse;

public class BenchmarkMessageHandler extends MessageHandlerBase<BenchmarkRequest, BenchmarkResponse> {

	protected BenchmarkMessageHandler(byte type, boolean isProtobufInput, GameServerEngine server) {
		super(type, isProtobufInput, server);
	}

	@Override
	protected MessageCreator<BenchmarkRequest, BenchmarkResponse> newRequestMessageConverter(byte type, boolean isProtobufInput, ServerContext server) {
		return new BenchmarkMessageCreator(isProtobufInput);
	}

	@Override
	public void start() throws Throwable {

	}

	@Override
	public void shutdown() {
		
	}

	@Override
	public void _handleRequest(BenchmarkRequest request, Session recipient, int inByteNum) {
		StringBuilder msgCheck = new StringBuilder();
		int byteArrayLen = request.getByteArrayLen();
		byte[] bytearray = request.getBytearray();
		msgCheck.append(" equal : ").append(byteArrayLen == bytearray.length);
		msgCheck.append("msg Len : ").append(byteArrayLen);
		msgCheck.append(", real msg len : ").append(bytearray.length);
		System.out.println(msgCheck.toString());

		BenchmarkResponse response = this.messageCreator.createResp();
		response.setData(bytearray);
		server.sendResponse(response, recipient);
	}
	
}