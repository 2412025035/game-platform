package com.zyd.game.engine.api;

/**
 * 会话串行执行器：把任务投递到"同一会话严格 FIFO、不同会话并行"的串行上下文。
 * <p>
 * <b>定位</b>：契约层（{@code api.handler.MessageAsynHandler}）需要"按会话串行执行"，我把它抽成接口，
 * 但它的实现在运行时模块（底层是 actor 邮箱，见 engine 的
 * {@code com.zyd.game.engine.session.SessionRequestLane}）。契约层不能依赖 actor，
 * 于是把能力抽成这个接口，由运行时实现。
 * <p>
 * <b>语义（我要求调用方必须知道）</b>：本方法<b>只入队并请求调度，立即返回</b>，
 * 任务体在目标会话自己的串行上下文里执行；调用方<b>不能</b>依赖"返回时任务已完成"。
 * 因此这里叫 critical（不可丢）而不是"同步执行"：关服时这些任务必须被消费完，
 * 但调用方仍需自行决定"提交被拒（邮箱满）时怎么收尾"——否则请求既不处理也不回包，
 * 客户端只能等超时。
 * <p>
 * <b>并发约定</b>：我要求实现线程安全（可从任意线程提交）；同一 {@code sessionIdKey}
 * 的任务严格 FIFO，这是"同会话串行"的唯一保证，调用方不得绕过它直接并发处理同一会话的请求。
 *
 * @see ServerContext#sessionRequestExecutor()
 */
public interface SessionRequestExecutor {

	/**
	 * 提交一个"不可丢"的任务到指定会话的串行上下文。我叫它 critical，是因为关服时它必须被消费完。
	 *
	 * @param sessionIdKey 会话 id（{@code SessionIdentifier.getSessionIdKey()}）
	 * @param task         任务体；只允许在串行上下文里执行，不要阻塞等待其它会话的结果
	 */
	void submitCritical(int sessionIdKey, Runnable task);
}