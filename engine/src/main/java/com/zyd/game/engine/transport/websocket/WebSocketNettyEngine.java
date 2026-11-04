package com.zyd.game.engine.transport.websocket;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.transport.NettyServerTransportEngine;
import com.zyd.game.engine.transport.TransportEndpoint;
import com.zyd.game.engine.transport.tls.TlsContextFactory;
import io.netty.channel.ChannelHandler;

/**
 * WebSocket传输引擎实现，基于Netty构建WebSocket服务端。
 * <p>
 * WebSocket通过HTTP升级握手建立连接（路径 {@code /ws}），握手完成后切换为
 * Binary WebSocket Frame 通信。
 * <p>
 * <b>端口是构造参数</b>（2026-10-14）：由 {@code TransportManager} 按 {@code transport.yaml}
 * 的 {@code transportEngines} 逐项传入。因此它可以与
 * {@link com.zyd.game.engine.transport.tcp.TCPNettyEngine} <b>同时</b>对外服务（各绑各的端口）。
 * <p>
 * 这里曾经写着"与 TCP 共享同一端口"——那是改造前的说法：两个引擎都读 {@code tcpServerPort}，
 * 同时启用时第二个必然在 {@code bind()} 时报 {@code Address already in use}。
 * <p>
 * <b>端点规格（含 TLS）也是构造参数</b>（2026-10-14 晚）：{@link TransportEndpoint} 里的
 * {@code tls} 非空时本引擎提供的是 {@code wss} —— 管线最前面多一个 {@code SslHandler}，
 * 并声明 ALPN {@code http/1.1}（{@link TlsContextFactory#ALPN_HTTP_1_1}）。
 * <b>H5 的实时通道就是这一条</b>：页面在 HTTPS 下用 {@code ws://} 会被浏览器的
 * mixed-content 规则拦掉，所以浏览器侧必须走 {@code wss}。
 *
 * @see NettyServerTransportEngine
 * @see WebSocketChannelInitializer
 * @see WebSocketBinaryFrameHandler
 */
public class WebSocketNettyEngine extends NettyServerTransportEngine {
    private final WebSocketSessionManager wsSessionManager;
    private volatile boolean isShutdown;

    public WebSocketNettyEngine(GameServerEngine server, TransportEndpoint endpoint) {
        super(server, new WebSocketSessionManager(server), "WebSocketNettyEngine", endpoint,
                TlsContextFactory.ALPN_HTTP_1_1);
        this.wsSessionManager = (WebSocketSessionManager) this.sessionManager;
        this.isShutdown = false;
    }

    @Override
    public WebSocketSessionManager getSessionManager() {
        return wsSessionManager;
    }

    boolean isShutdown() {
        return isShutdown;
    }

    @Override
    protected ChannelHandler createChannelInitializer() {
        WebSocketBinaryFrameHandler webSocketBinaryFrameHandler = new WebSocketBinaryFrameHandler(server, wsSessionManager);
        return new WebSocketChannelInitializer(this, webSocketBinaryFrameHandler, sessionManager, getSslContext());
    }

    @Override
    protected void _rollbackOnce() {
        this.isShutdown = true;
        super._rollbackOnce();
    }
}