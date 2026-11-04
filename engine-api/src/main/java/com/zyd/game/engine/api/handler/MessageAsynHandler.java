package com.zyd.game.engine.api.handler;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.session.Session;

/**
 * 异步消息处理器基类。我把请求投到"按会话串行"的执行器，让同一会话不并发、不同会话并行。
 * <p>
 * 与 {@link MessageHandlerBase}（同步处理）不同，此类的 {@link #handleRequest}
 * 方法会将消息反序列化和业务处理封装为任务，提交到按会话 id 串行化的上下文
 * （运行时是 actor 邮箱，见 {@code com.zyd.game.engine.session.SessionRequestLane}），
 * 保证同一会话的请求串行执行，不同会话的请求并行执行。
 * <p>
 * <b>我为什么不直接引用 SessionRequestLane</b>：那是运行时模块的静态入口，
 * 契约层引用它就会把 actor 依赖带进来。这里通过
 * {@link ServerContext#sessionRequestExecutor()} 取得能力，实现在运行时。
 * <p>
 * <b>并发约定</b>：我把 {@link #handleRequest} 做成 {@code final}（子类不得覆写）——
 * 它保证"同会话串行"这条不变量不被绕过；覆写会让请求回到 IO 线程并发执行，
 * 而这种错误在类型上看不出来（由 {@code LaneRoutedHandlerContractTest} 守住）。
 *
 * @param <REQ>  请求类型
 * @param <RESP> 响应类型
 * @see ServerContext#sessionRequestExecutor()
 * @see MessageHandlerBase
 */
public abstract class MessageAsynHandler<REQ, RESP> extends MessageHandlerBase<REQ, RESP> {

	protected MessageAsynHandler(byte type, boolean isProtobufInput, ServerContext server) {
		super(type, isProtobufInput, server);
	}

	@Override
	final public void handleRequest(MyByteBuffer input, Session recipient, int inByteNum) {
		// 我按"关键消息"提交：它有副作用，关服时必须消费完（不能像旧 MultiWorkers 那样队列满就静默丢弃）。
		server.sessionRequestExecutor().submitCritical(recipient.getSessionIdKey(), () -> {
			REQ REQ = messageCreator.createReq(input);
			_handleRequest(REQ, recipient, inByteNum);
		});
	}
}