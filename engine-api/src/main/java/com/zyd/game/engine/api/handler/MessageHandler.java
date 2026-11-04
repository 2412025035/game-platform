package com.zyd.game.engine.api.handler;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.session.Session;

/**
 * 消息处理器抽象基类。我把"按类型分派"的入口统一到这里，运行时只认这一个类型。
 * <p>
 * 每种消息类型（Admin、Protobuf扩展、PingPong等）对应一个 MessageHandler 实例，
 * 由运行时模块的 {@code MessageHandlerFactory} 根据消息类型byte值创建和管理。
 * <p>
 * <b>定位</b>：我把它留成"协议实现方"的扩展点（与业务扩展 {@code api.extension.Extension} 并列）——
 * 写一个自定义消息类型的处理器要继承它。因此它只依赖 {@link ServerContext}，
 * 不依赖运行时门面，处理器编译时不必带上 Netty 传输 / YAML 配置解析。
 * <p>
 * <b>并发约定</b>：我明确 {@link #handleRequest} 由 IO 线程调用（可能并发），
 * 需要"同会话串行"的处理器应继承 {@link MessageAsynHandler}（经会话串行执行器投递），
 * 不要在这里自己起线程。处理器实例由工厂持有，{@code start}/{@code shutdown} 各调用一次。
 *
 * @see MessageHandlerBase
 * @see MessageAsynHandler
 */
public abstract class MessageHandler {

	protected final ServerContext server;
	protected final byte type;

	protected MessageHandler(byte type, ServerContext server) {
		this.type = type;
		this.server = server;
	}

	abstract public void start() throws Throwable;

	abstract public void shutdown();

	/**
	 * 处理一条已分帧的请求。我把"同会话串行"交给子类选择（见 {@link MessageAsynHandler}），这里只定签名。<br>
	 *
	 * @param input     接收数据内容,不含消息类型(已被取出)
	 * @param recipient 接收的会话
	 * @param inByteNum 消息字节数
	 */
	abstract public void handleRequest(MyByteBuffer input, Session recipient, int inByteNum);

    public void reloadResource() {
    }

}