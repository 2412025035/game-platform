/**
 * WebSocket 传输实现：Netty 引擎、升级握手、二进制帧处理、WS 版会话。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.transport.websocket.WebSocketNettyEngine}
 * （{@code engine.yaml} 里按类名配置的实现）、
 * {@link com.zyd.game.engine.transport.websocket.WebSocketChannelInitializer}（管线装配）、
 * {@link com.zyd.game.engine.transport.websocket.HttpRequestHandler}
 * （升级完成前的 HTTP 请求）、
 * {@link com.zyd.game.engine.transport.websocket.WebSocketBinaryFrameHandler}
 * （升级完成后的二进制帧）、{@code WebSocketSessionImpl} / {@code WebSocketSessionManager}。
 *
 * <p>
 * <b>为什么帧处理分两段</b>：升级完成前走 HTTP、完成后走二进制帧，两者分开是为了让
 * "尚未升级的连接"不会被当成业务帧解析。
 *
 * <p>
 * <b>{@code ws} 与 {@code wss} 是同一条路径</b>：端点配了 {@code tls} 块时管线最前面多一个
 * {@code SslHandler}（ALPN 声明 {@code http/1.1}），其余（升级握手、帧格式、会话生命周期）
 * 逐字节相同 —— 见 {@link com.zyd.game.engine.transport.websocket.WebSocketChannelInitializer}。
 * <b>H5 的实时通道就是 {@code wss}</b>：HTTPS 页面里的 {@code ws://} 会被浏览器的
 * mixed-content 规则拦掉，而自签证书在浏览器里直接失败（要受信任 CA 签发且域名匹配）。
 *
 * <p>
 * <b>依赖方向</b>：{@code transport.websocket -> transport}（基类）、
 * {@code -> transport.tls}（插 {@code SslHandler}）、{@code -> session}、
 * {@code -> util}、{@code -> log}、{@code -> 门面包}；{@code <-> session} 是已知双向边。
 */
package com.zyd.game.engine.transport.websocket;
