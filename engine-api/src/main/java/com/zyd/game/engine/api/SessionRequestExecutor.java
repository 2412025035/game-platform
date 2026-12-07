package com.zyd.game.engine.api;

/**
 * 会话串行执行器：把任务投递到"同一会话严格 FIFO、不同会话并行"的串行上下文。
 * <p>
 * <b>定位</b>：契约层（{@code api.handler.MessageAsynHandler}）需要"按会话串行执行"，我把它抽成接口，
 * 但它的实现在运行时模块（底层是 actor 邮箱，见 engine 的
 * {@code com.zyd.game.engine.session.SessionRequestLane}）。契约层不能依赖 actor，
 * 于是把能力抽成这个接口，由运行时实现。
 * <p>
 * <b>语义（调用方必须知道）</b>：本方法<b>只入队并请求调度，立即返回</b>，
 * 任务体在目标会话自己的串行上下文里执行；调用方<b>不能</b>依赖"返回时任务已完成"。
 * "异步"不等于"可丢"：这里投递的请求在关服时必须被消费完，所以它与
 * {@code SessionRequestLane.submitDroppable}（会话事件：关闭 / 空闲，满邮箱可丢）是两条
 * 不同口径的入口。但调用方仍需自行决定"提交被拒（邮箱满）时怎么收尾"——
 * 用 {@link #trySubmit} 问"是否真的入队了"，否则请求既不处理也不回包，客户端只能等超时。
 * <p>
 * <b>并发约定</b>：我要求实现线程安全（可从任意线程提交）；同一 {@code sessionIdKey}
 * 的任务严格 FIFO，这是"同会话串行"的唯一保证，调用方不得绕过它直接并发处理同一会话的请求。
 *
 * @see ServerContext#sessionRequestExecutor()
 */
public interface SessionRequestExecutor {

	/**
	 * 提交一个"不可丢"的任务到指定会话的串行上下文；关服时它必须被消费完。
	 * <p>
	 * 为什么不是"提交即保证执行"：邮箱有容量上限，满时该任务不会被接受，也不会抛异常
	 * （上层 handler 不能因为一次提交失败就炸掉整条入站链路）。要判断"到底进去没有"，
	 * 用 {@link #trySubmit}。
	 *
	 * @param sessionIdKey 会话 id（{@code SessionIdentifier.getSessionIdKey()}）
	 * @param task         任务体；只允许在串行上下文里执行，不要阻塞等待其它会话的结果
	 */
	void submit(int sessionIdKey, Runnable task);

	/**
	 * 提交一个"不可丢"的任务，并<b>告诉调用方是否真的入队</b>（P1-3，2026-12-07）。
	 * <p>
	 * <b>为什么要有返回值</b>：{@link #submit} 过去只入队、不报告结果，于是邮箱满时
	 * 调用方既拿不到信号也收不到回包，客户端只能等超时。现在调用方（{@code MessageAsynHandler}）
	 * 据此做两件事：<b>释放入站缓冲</b>、并回调 {@code onRequestRejected}（默认记 WARN）。
	 * <p>
	 * <b>默认实现</b>为"调用 {@link #submit} 并返回 {@code true}"：老实现（包括用例里的
	 * 同步执行器）不需要改就能继续工作。<b>运行时实现</b>（{@code SessionRequestLane}）在邮箱满时
	 * 返回 {@code false}，而不是抛异常。
	 * <p>
	 * <b>并发约定</b>：与 {@link #submit} 相同（线程安全、只入队不阻塞）。
	 * 返回 {@code false} 时任务<b>一定没有执行</b>，调用方必须自行收尾（释放资源/回错误码）。
	 *
	 * @param sessionIdKey 会话 id
	 * @param task         任务体
	 * @return {@code true} = 已入队；{@code false} = 被拒（任务不会执行）
	 */
	default boolean trySubmit(int sessionIdKey, Runnable task) {
		submit(sessionIdKey, task);
		return true;
	}
}