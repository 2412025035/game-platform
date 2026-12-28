package com.zyd.game.engine.api.handler;

import java.util.concurrent.atomic.AtomicBoolean;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.log.EngineLogger;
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
		final int sessionIdKey = recipient.getSessionIdKey();
		// 我按"关键消息"提交：它有副作用，关服时必须消费完（不能像旧 MultiWorkers 那样队列满就静默丢弃）。
		// 所有权标记：正常情况由任务体释放；提交<b>被拒/同步失败</b>时任务永远不会跑，由下面释放。
		// 提交失败与任务执行通常不会并发（执行器要么接收任务，要么拒绝/抛出），
		// 但为兼容"在 trySubmit 里先跑任务再抛异常"的非契约执行器，用 CAS 保证恰好释放一次。
		final FrameTask task = new FrameTask(input, recipient, inByteNum);
		boolean accepted;
		try {
			accepted = server.sessionRequestExecutor().trySubmit(sessionIdKey, task);
		} catch (Throwable t) {
			// 提交本身抛异常（例如执行器实现不返回 false 而是直接抛 RejectedExecutionException）：
			// 同样按"被拒"处置 —— 释放缓冲并回调，<b>不往上传</b>。
			// 往上抛会被 AbstractInboundHandler 当成读异常 → 关掉一条完全合法的连接，
			// 而真正的原因是"这台服务器现在忙"，那是限流问题，不是协议错误。
			task.releaseIfOwned();
			onRequestRejected(recipient, inByteNum, t);
			return;
		}
		if (!accepted) {
			// 邮箱满 / runtime 已关闭：任务没入队，缓冲由提交方释放。
			task.releaseIfOwned();
			onRequestRejected(recipient, inByteNum, null);
		}
	}

	/** 每请求 1 个固定字段任务对象，合并原先的 AtomicBoolean + lambda 两个分配。 */
	private final class FrameTask implements Runnable {
		private final MyByteBuffer input;
		private final Session recipient;
		private final int inByteNum;
		private final AtomicBoolean owned = new AtomicBoolean(true);

		FrameTask(MyByteBuffer input, Session recipient, int inByteNum) {
			this.input = input;
			this.recipient = recipient;
			this.inByteNum = inByteNum;
		}

		@Override
		public void run() {
			try {
				REQ request = messageCreator.createReq(input);
				_handleRequest(request, recipient, inByteNum);
			} finally {
				// 帧缓冲的所有权在这里（P0-8，2026-12-04）：必须在 _handleRequest 之后释放 ——
				// 请求对象可能惰性读取缓冲（心跳 PB 实现如此）。池化后漏 release 就是池泄漏。
				releaseIfOwned();
			}
		}

		/** 任务体与提交失败分支只会有一方生效，兼容非契约的"先执行再抛异常"执行器。 */
		private void releaseIfOwned() {
			if (owned.compareAndSet(true, false)) {
				input.release();
			}
		}
	}

	/**
	 * 请求<b>没能入队</b>时的回调（P1-3，2026-12-07）。
	 * <p>
	 * <b>为什么需要它</b>：过去邮箱满时提交方拿不到任何信号 —— 请求既不处理也不回包，
	 * 客户端只能等超时，而服务端日志里什么都没有。现在拒绝是<b>可见</b>的（默认记 WARN），
	 * 业务处理器也可以覆写它回一个"服务器繁忙"错误码，或按策略断开洪泛连接。
	 * <p>
	 * <b>默认实现只记日志、不回包</b>：回包需要知道协议格式（心跳/CmdPb/admin 各不相同），
	 * 契约层不该猜；而"记一条带 sessionId/type/字节数的 WARN"已经能回答"为什么这条请求没回"。
	 * <p>
	 * <b>调用上下文</b>：IO 线程（Netty EventLoop）。实现里不要阻塞，也不要再提交到同一个会话邮箱
	 * （很可能还是满的）。
	 *
	 * @param recipient 会话（不会被释放，调用方仍持有它）
	 * @param inByteNum 本条请求的字节数
	 * @param cause     提交时抛出的异常；{@code null} 表示执行器明确返回了 false
	 */
	protected void onRequestRejected(Session recipient, int inByteNum, Throwable cause) {
		EngineLogger.defaultLog.warn(
				"<MessageAsynHandler> 请求被拒绝（会话邮箱满 / runtime 已关闭），本条请求未处理：type={}, sessionId={}, inByteNum={}",
				type, recipient == null ? null : recipient.getSessionIdKey(), inByteNum, cause);
	}
}