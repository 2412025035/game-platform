/**
 * 引擎端口适配层：业务侧只依赖少量窄接口（回包 / 关会话 / 管理应答），
 * 由组合根在启动期注入引擎实现（{@link EnginePbResponseSender} 等）。
 *
 * <h2>它为什么存在</h2>
 * 业务代码（{@code UserHandler} / {@code UserManager} / {@code admin}）需要「按 cmd 给某个会话发一条 PB」
 * 「关掉某个会话」「给管理会话回一条 AdminResponse」这三件事，但它们不应该直接持有引擎上下文 ——
 * 直接持有会让每个用例都要装配一个 {@code ServerContext}。端口把「业务要什么」与「引擎怎么发」隔开。
 *
 * <h2>为什么是端口而不是直接调 ServerContext</h2>
 * 端口只有几个方法，测试可以用 lambda 或匿名类替身；直接调 {@code ServerContext} 则需要构造
 * 一个大的引擎门面。默认实现是 {@code NOT_INSTALLED} 哨兵：组合根漏装时启动链会响亮失败，
 * 而不是「命令发了、没有回包、日志干净」。
 *
 * <h2>边界</h2>
 * 只做转发，<b>不改语义</b>：不吞异常、不做默认值兜底、不缓存。
 *
 * <h2>并发</h2>
 * 实现必须线程安全（登录/踢人在不同会话的串行上下文里调用；管理命令在会话 lane 上执行）。
 */
package com.zyd.game.gameserver.compat;
