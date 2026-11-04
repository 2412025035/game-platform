package com.zyd.game.engine.handler.pingpong;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.message.MessageCreator;
import com.zyd.game.engine.message.pingpong.PingPongMessageCreator;
import com.zyd.game.engine.api.message.pingpong.PingPongRequest;
import com.zyd.game.engine.api.message.pingpong.PingPongResponse;
import com.zyd.game.engine.api.handler.MessageHandlerBase;

/**
 * 心跳消息处理器，同步处理PingPong请求，直接返回Pong响应。
 * <p>
 * <b>为什么刻意不投递到 {@code SessionRequestLane}</b>（不是漏改）：
 * <ul>
 *   <li>心跳没有业务状态，投递只会多付"入队 → 调度 → 线程切换"的代价，却换不到任何串行化收益；</li>
 *   <li>心跳是会话存活/校验判定的高频路径，排在业务消息之后会让 RTT 抖动；</li>
 *   <li>它的响应不依赖任何共享状态（只回显时间戳），在 IO 线程上执行不存在竞态。</li>
 * </ul>
 * 判据：需要"同会话串行"的是会读写共享业务状态的消息；心跳不满足这个前提。
 */
public class PingPongMessageHandler extends MessageHandlerBase<PingPongRequest, PingPongResponse> {

	protected PingPongMessageHandler(byte type, boolean isProtobufInput, GameServerEngine server) {
		super(type, isProtobufInput, server);
	}

	@Override
	protected MessageCreator<PingPongRequest, PingPongResponse> newRequestMessageConverter(byte type, boolean isProtobufInput, ServerContext server) {
		return new PingPongMessageCreator(isProtobufInput);
	}

	@Override
	public void _handleRequest(PingPongRequest request, Session recipient, int inByteNum) {
		PingPongResponse response = this.messageCreator.createResp();
		try {
			if (request.existsClientTimestamp()) {
				double clientTimestamp = request.getClientTimestamp();
				double serverTimestamp = System.currentTimeMillis();
				response.setClientTimestamp(clientTimestamp);
				response.setServerTimestamp(serverTimestamp);
			}
			server.sendResponse(response, recipient);
		} finally {
			response.clear();
			request.clear();
		}
	}

}