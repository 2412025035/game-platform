/**
 * <b>游戏服侧的跨服调用接入点</b>：持有到跨服进程的连接，把一次跨服调用发出去并解回结论。
 *
 * <p><b>形态</b>（用户 2026-11-05 拍板）：跨服进程类似 mainserver 但不对接游戏用户；
 * 游戏服里「涉及跨服 / 跨进程的用户请求」通过本包发过去，由跨服按固定的战区版本路由并处理。
 *
 * <p><b>生命周期</b>：单路网关由 {@code com.zyd.game.gameserver.crossserver.CrossServerGatewayExtension}、
 * 多路网关由 {@code com.zyd.game.gameserver.crossserver.CrossServerRouterGatewayExtension} 的
 * {@code init()} / {@code destroy()} 转调。默认<b>关闭</b>：
 * {@code -Dcom.zyd.game.crossserver.clientConfigPath} 未设置时不创建单路网关，只打一行 INFO。
 *
 * <p><b>业务怎么拿到网关</b>：用 {@link com.zyd.game.gameserver.crossserver.CrossServerRuntime#current}
 * 按用途取 —— 使用者（业务处理器、排障命令）拿不到扩展实例，{@code ServerContext} 没有
 * 「按类型取扩展」。登记处在启动成功后写入、关闭前先注销（顺序见扩展的 {@code destroy()}）。
 *
 * <p><b>边界（业务必须知道）</b>：
 * <ul>
 *   <li><b>不重试</b>：跨服操作可能不幂等（发奖、扣资源），自动重试会把一次超时变成两次副作用；
 *       要重试由业务按结论决定（{@code NO_ROUTE} / {@code UNSUPPORTED} 重试没有意义）；</li>
 *   <li><b>建网关不等于连上了</b>：gRPC 通道惰性连接，第一次调用才会发现连不上（抛传输异常）；</li>
 *   <li><b>「没拿到结论」与「拿到了结论」分开</b>：传输故障抛 {@code StatusRuntimeException}；
 *       服务端的结论走返回值（{@code OK} / {@code VERSION_MISMATCH} / {@code NO_ROUTE} /
 *       {@code UNSUPPORTED} / {@code INVALID_ARGUMENT} / {@code FAILED}；后三者的协议层来源是
 *       {@code UNSUPPORTED} / {@code INVALID_ARGUMENT} / {@code FAILED}，前两者是 {@code REJECTED}
 *       的原因码，见 {@code server-rpc/docs/crossserver-process.md} §10）。</li>
 * </ul>
 *
 * <p><b>并发</b>：网关不可变，{@code call} 线程安全；关闭只由生命周期线程调用一次（可重复调用）。
 */
package com.zyd.game.gameserver.crossserver;
