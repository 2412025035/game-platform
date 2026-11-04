package com.zyd.game.actor.pool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * actor 模块自己的日志出口。我刻意不依赖消费方的日志类：底层包反向依赖上层就没法独立成模块。
 * <h2>为什么不能复用消费方的日志类</h2>
 * 本模块是**底层架构包**：它的定位是"谁都可以依赖，它不依赖谁"。过去这些类通过
 * {@code com.zyd.game.engine.EngineLogger} 打日志，等于让底层包反向依赖上层引擎 ——
 * 结果是这个包**无法独立成模块**（这也是它被抽出来的原因）。
 * 所以这里只依赖 slf4j 门面，日志实现由消费方（应用）自己决定。
 * <h2>日志名（改日志配置前必读）</h2>
 * 日志器名是 <b>{@code com.zyd.game.actor.pool.default}</b>（{@code 本类所在包名 + ".default"}）。
 * 这与抽出之前不同 —— 那时是 {@code com.zyd.game.engine.default}。
 * 日志配置（log4j2.xml / logback.xml）是按<b>日志器名</b>匹配的，
 * 所以消费方的配置里必须覆盖 {@code com.zyd.game.actor}（例如 {@code <Logger name="com.zyd.game.actor" .../>}），
 * 否则 actor 的日志会**静默落到 root 的默认级别上** —— 表现为"抽出去之后 actor 的日志不见了/变多了"，
 * 而配置里看起来一切正常。
 * <h2>并发约定</h2>
 * 无状态、不可实例化；{@link #defaultLog} 是 slf4j 的线程安全 {@link Logger}，可被任意线程共享。
 */
public final class ActorLog {

	/**
	 * actor 模块的通用日志出口。我把名字固定下来，好让消费方的日志配置能稳定匹配到它。
	 * <p>
	 * 名字固定为 {@code com.zyd.game.actor.pool.default}：不要改成按调用类名取日志器，
	 * 否则日志配置里就得逐个类名去匹配，而"漏配一个类"是不可见的。
	 */
	public static final Logger defaultLog = LoggerFactory.getLogger(ActorLog.class.getPackage().getName() + ".default");

	private ActorLog() {
	}
}