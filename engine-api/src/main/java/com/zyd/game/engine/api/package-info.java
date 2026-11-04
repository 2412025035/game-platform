/**
 * 引擎契约层根包。我把 {@link com.zyd.game.engine.api.ServerContext} 与
 * {@link com.zyd.game.engine.api.SessionRequestExecutor}。
 *
 * <p>
 * 这两个类型是"契约层向运行时请求服务"的唯一入口，其余包都是可被消费方直接使用的模型与抽象。
 *
 * <p>
 * <b>依赖方向</b>：本包只依赖本模块内的其它契约包与第三方协议库；
 * <b>不得</b>依赖 engine 运行时模块（由 {@code PackageStructureTest} 守住）。
 */
package com.zyd.game.engine.api;