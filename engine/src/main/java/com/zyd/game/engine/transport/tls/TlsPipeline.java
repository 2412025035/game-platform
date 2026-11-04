package com.zyd.game.engine.transport.tls;

import io.netty.channel.Channel;
import io.netty.handler.ssl.SslContext;

/**
 * 把 {@code SslHandler} 插到管线<b>最前面</b>的那一处判空 —— 两条传输通道共用这一个实现。
 *
 * <h2>为什么要单独一个类</h2>
 * "插 TLS"只有两步（判空 + {@code addFirst}），但两条通道（{@code transport.tcp} 与
 * {@code transport.websocket}）各写一遍就必然漂移：一边忘了判空 → 明文端点在
 * {@code addFirst(null)} 上 NPE；一边插到了中间 → TLS 握手报文被业务处理器当成业务字节
 * （现象是"偶发解析错误"，与加密完全看不出关系）。所以位置与判空都只在这里定义。
 *
 * <h2>为什么必须在最前面</h2>
 * 管线上排在 {@code SslHandler} 之前的处理器看到的都是<b>密文</b>；
 * 排在它之后的才拿到解密后的字节。TCP 的帧处理器与 WebSocket 的 HTTP/WebSocket 处理器
 * 都属于后者，所以 {@code addFirst} 是唯一正确的插入点。
 *
 * <h2>加密默认关闭的落地点</h2>
 * {@code context == null}（端点没写 {@code tls} 块）时本方法<b>什么都不做</b> ——
 * 管线与改造前逐字节相同，明文路径的行为没有任何变化。
 *
 * <h2>并发约定</h2>
 * 无状态静态方法；每个新连接调用一次（在 Netty 的事件循环线程上），
 * 传入的 {@code SslContext} 是共享的、线程安全的。
 */
public final class TlsPipeline {

    /** 管线里 {@code SslHandler} 的名字（诊断时按名查找比按类型找更稳）。 */
    public static final String HANDLER_NAME = "tls";

    private TlsPipeline() {
    }

    /**
     * 若该端点启用了 TLS，把 {@code SslHandler} 插到 {@code channel} 管线最前面。
     *
     * @param channel 新建立的连接（服务端侧）
     * @param context 端点共享的服务端上下文；{@code null} = 明文（什么都不做）
     */
    public static void addIfEnabled(Channel channel, SslContext context) {
        if (context == null) {
            return;
        }
        channel.pipeline().addFirst(HANDLER_NAME, context.newHandler(channel.alloc()));
    }
}
