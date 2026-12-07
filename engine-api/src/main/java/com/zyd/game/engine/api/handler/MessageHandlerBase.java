package com.zyd.game.engine.api.handler;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.message.MessageCreator;

/**
 * 同步消息处理器基类：我把它定位成"在 Netty IO 线程里直接处理"的那一类，轻量消息用它。
 * <p>
 * 我固定的处理流程：反序列化请求 → 调用业务方法 → 序列化响应 → 写回 Session。
 * <p>
 * 重量级业务不要用它（会占住 IO 线程）：我为此另留了 {@link MessageAsynHandler}。
 * <p>
 * <b>我要求子类构造器声明 {@code GameServerEngine} 形参</b>（不是本基类的 {@code ServerContext}）：
 * 运行时工厂按 {@code (byte, boolean, GameServerEngine)} 精确查找构造器，
 * 改形参类型会让"找不到构造器"在启动期才暴露。
 *
 * @param <REQ>  请求类型
 * @param <RESP> 响应类型
 * @see MessageHandler
 * @see MessageAsynHandler
 */
public abstract class MessageHandlerBase<REQ, RESP> extends MessageHandler {
    protected final MessageCreator<REQ, RESP> messageCreator;

    protected MessageHandlerBase(byte type, boolean isProtobufInput, ServerContext server) {
        super(type, server);
        this.messageCreator = newRequestMessageConverter(type, isProtobufInput, server);
    }

    protected abstract MessageCreator<REQ, RESP> newRequestMessageConverter(byte type, boolean isProtobufInput, ServerContext server);

    /**
     * 处理器启动钩子。我默认空实现：只有自己持有线程 / 连接 / 定时器等资源的处理器才需要覆写。
     * <p>
     * 我把它放在基类而不是让每个"没有资源"的子类各挂一个空方法：{@link MessageHandler} 把它声明为抽象，
     * 于是空实现到处都是，读代码时分不清"空"是设计还是漏改。
     */
    @Override
    public void start() throws Throwable {
    }

    /**
     * 处理器关闭钩子。我同样默认空实现，理由见 {@link #start()}。
     */
    @Override
    public void shutdown() {
    }

    @Override
    public void handleRequest(MyByteBuffer input, Session recipient, int inByteNum) {
        try {
            REQ request = this.messageCreator.createReq(input);
            _handleRequest(request, recipient, inByteNum);
        } finally {
            // 入站帧缓冲的所有权在这里（P0-8，2026-12-04）：AbstractInboundHandler 切出来的每一帧
            // 只交给处理器一次，处理器处理完必须释放。必须放在 _handleRequest 之后而不是
            // createReq 之后 —— 请求对象可能<b>惰性</b>读取缓冲（心跳的 PB 实现就是这样）。
            // 现在是 Unpooled（堆）缓冲，不释放只是多等一次 GC；一旦改成池化缓冲，不释放就是池泄漏。
            input.release();
        }
    }

    abstract public void _handleRequest(REQ request, Session recipient, int inByteNum);

    public final RESP createResp() {
        return this.messageCreator.createResp();
    }

}