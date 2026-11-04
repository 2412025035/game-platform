/**
 * TCP 传输实现：Netty 引擎、Channel 管线、TCP 版会话。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.transport.tcp.TCPNettyEngine}
 * （{@code engine.yaml} 里按类名配置的实现）、
 * {@link com.zyd.game.engine.transport.tcp.TcpChannelInitializer}（管线装配）、
 * {@link com.zyd.game.engine.transport.tcp.TcpInboundHandler}（把 {@code ByteBuf}
 * 与会话交给基类）、{@code TCPSessionImpl} / {@code TcpSessionManager}。
 *
 * <p>
 * <b>拆帧在哪</b>：不在本包的 {@code TcpInboundHandler} 里 —— 它只做"从 Channel 取会话 +
 * 把 {@code ByteBuf} 原样交给基类"；粘包/分包由
 * {@link com.zyd.game.engine.transport.AbstractInboundHandler} 统一处理。
 * 因此"TCP 与 WebSocket 的拆帧行为不一致"这类问题只可能出在基类。
 *
 * <p>
 * <b>依赖方向</b>：{@code transport.tcp -> transport}（基类）、{@code -> session}、
 * {@code -> log}、{@code -> 门面包}；{@code <-> session} 是已知双向边。
 */
package com.zyd.game.engine.transport.tcp;
