package com.zyd.game.gameserver.log;

/**
 * <b>异步写库的抽象</b>：按周期或累计条数触发 {@link #flush(boolean)}。
 *
 * <p><b>{@code flush(true)} 与 {@code flush(false)} 的区别</b>：前者要等写完才返回，
 * 用于关服与「下一次读必须看到这次写」的场景；后者只催一下，立即返回。
 * 调用方必须按语义选，把阻塞写成非阻塞是「数据看起来丢了」的常见来源。
 *
 * <p><b>为什么不让实现自己决定周期</b>：周期与条数阈值是部署配置（不同库的承压能力不同），
 * 由组合根传进来；实现只负责「到点了就刷」。
 */
public interface DbAsynWriter {

	String getName();

	long getPeriodMS();

	void flush(boolean block);

}
