package com.zyd.game.engine.handler;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.api.exception.IllegalRequestTypeException;
import com.zyd.game.engine.api.handler.MessageHandler;
import com.zyd.game.engine.api.handler.MessageHandlerBase;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.message.cmd.CmdPbResponse;
import com.zyd.game.engine.handler.admin.AdminMessageHandler;
import com.zyd.game.engine.handler.cmd.CmdPbMessageHandler;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 消息处理器工厂，根据消息类型(byte)创建和管理对应的 {@link MessageHandler}。
 * <p>
 * 作为 {@link Command} 参与服务器生命周期：
 * <ul>
 *   <li>启动时：根据配置反射创建所有消息处理器实例并启动</li>
 *   <li>关闭时：依次关闭所有消息处理器</li>
 * </ul>
 * <p>
 * 消息类型与处理器的映射关系由 {@link EMessageHandler} 枚举定义。
 * <p>
 * <b>处理器自己的前置校验在这里变成"启动期可见失败"</b>：处理器的构造器会做自己的前置校验
 * （例如 CmdPb 族要求 proto 资源路径已由系统属性注入，见
 * {@link com.zyd.game.engine.handler.cmd.CmdPbMessageHandler}），
 * 失败时本类会以"哪个 type / 哪个处理器类 + 根因"的形式抛出 —— 见 {@link #createInstance}。
 *
 * @see EMessageHandler
 * @see MessageHandler
 */
public class MessageHandlerFactory extends Command {

	private final GameServerEngine server;
	private MessageHandler[] messageHandlers;

	public MessageHandlerFactory(GameServerEngine server) {
		this.server = server;
	}

	@Override
	public LifecycleStage stage() {
		return LifecycleStage.HANDLER;
	}

	@Override
	protected void _executeOnce() throws Throwable {
		MessageHandlerFactoryConfig config = MessageHandlerFactoryConfig.fromYaml(server.getConfig().getMessageHandlerFactoryYaml());
		// 新批次（P0-6）：两个 CmdPb 处理器读的是同一批 proto 路径，本批次只允许实际加载一次。
		server.protoResourceLoadState().beginBatch();
		this.messageHandlers = new MessageHandlerBase[config.messageHandlerInfos.length];
		for (byte i = 0; i < messageHandlers.length; i++) {
			if (config.messageHandlerInfos[i] == null) {
				continue;
			}
			this.messageHandlers[i] = createInstance(config.messageHandlerInfos[i], i, server);
		}
		for (MessageHandler messageHandler : this.messageHandlers) {
			if (messageHandler != null) {
				messageHandler.start();
			}
		}
	}

	@Override
	protected void _rollbackOnce() {
		for (MessageHandler messageHandler : this.messageHandlers) {
			if (messageHandler != null) {
				messageHandler.shutdown();
			}
		}
	}

	/**
	 * 反射创建单个处理器。
	 * <p>
	 * <b>为什么必须把 {@code InvocationTargetException} 拆分</b>：处理器的构造器里会做自己的前置校验
	 * （例如 {@link com.zyd.game.engine.handler.cmd.CmdPbMessageHandler} 要求 proto 资源路径已由系统属性注入），
	 * 而反射调用把构造器抛出的异常包成 {@code InvocationTargetException} ——
	 * 它的 {@code getMessage()} 是 <b>null</b>，于是"少配了一个系统属性"在控制台上表现为
	 * <b>一句没有内容的异常</b>，正是"报错里看不出原因"的那类失败。
	 * 这里取出根因，并按"哪个 type / 哪个处理器类"重新抛出。
	 */
	private static MessageHandler createInstance(MessageHandlerFactoryConfig.MessageHandlerInfo messageHandlerInfo, byte type, GameServerEngine server) throws Throwable {
		Constructor<? extends MessageHandler> constructor = messageHandlerInfo.clazz.getDeclaredConstructor(byte.class, boolean.class, GameServerEngine.class);
		constructor.setAccessible(true);
		try {
			return constructor.newInstance(type, messageHandlerInfo.isProtoMsgInput(), server);
		} catch (InvocationTargetException e) {
			Throwable cause = e.getCause() == null ? e : e.getCause();
			throw new IllegalStateException("<MessageHandlerFactory> 创建处理器失败: type=" + type + " -> "
					+ messageHandlerInfo.clazz.getName() + "。根因: " + cause, cause);
		}
	}

	public MessageHandler getMessageHandler(byte type) {
		if (type < 0 || type >= messageHandlers.length) {
			throw new IllegalRequestTypeException(String.format("<MessageHandlerFactory> in request type:%d <0 || >=%d", type, messageHandlers.length));
		}
		MessageHandler messageHandler = messageHandlers[type];
		if (messageHandler == null) {
			throw new IllegalRequestTypeException(String.format("<MessageHandlerFactory> in request type:%d is null", type));
		}
		return messageHandler;
	}

	public AdminMessageHandler getAdminMessageHandler() {
		return (AdminMessageHandler) messageHandlers[EMessageHandler.ADMIN.type];
	}

	public CmdPbMessageHandler<?, ? extends CmdPbResponse> getCmdPbWithSeqMessageHandler() {
		return (CmdPbMessageHandler<?, ? extends CmdPbResponse>) messageHandlers[EMessageHandler.CMD_PB_WITH_SEQ.type];
	}

	public CmdPbMessageHandler<?, ? extends CmdPbResponse> getCmdPbWithoutSeqMessageHandler() {
		return (CmdPbMessageHandler<?, ? extends CmdPbResponse>) messageHandlers[EMessageHandler.CMD_PB_WITHOUT_SEQ.type];
	}

	/**
	 * 重新加载所有已注册处理器的资源（扩展/映射文件等），供管理命令在运行时触发。
	 * <p>
	 * <b>为什么是 public</b>：调用方 {@code AdminMessageHandler} 在 {@code handler.admin} 包，
	 * 与本类不同包（2026-10-10 拆包前两者同属 {@code handler}）。这里选择放宽可见性，
	 * 而不是把调用挪进本包 —— "重载处理器资源"本来就是给管理命令用的入口。
	 * <p>
	 * <b>为什么返回 {@link ResourceReloadReport} 而不是 {@code void}</b>（2026-11-20 改）：
	 * 过去这里把每条失败打成 error 日志就结束，而 {@code reload_proto} 的应答恒为
	 * {@code SUCCESS} —— 协议资源坏了、一个处理器都没重载成功，GM 看到的仍是 SUCCESS，
	 * 只能翻日志才知道；而日志里那两条 {@code reload requestHandler type=...} 也分不清
	 * 是"重载成功"还是"这条处理器本来就没有资源要重载"（基类 {@code reloadResource()} 是空实现）。
	 * 现在失败进返回值，由命令决定应答码与正文。本方法仍然<b>不抛</b>：
	 * 一个处理器的资源坏了不该让其余处理器不重载。
	 *
	 * @return 参与个数与失败明细；{@link ResourceReloadReport#isSuccess()} 为假时，
	 *         调用方必须把它当失败回给 GM，而不是记日志了事
	 */
	public ResourceReloadReport reload() {
		// 每次 reload 是一个新批次（P0-6）：必须重置，否则「第二次 reload_proto」会被当成
		// 「同一批次已经加载过」而静默跳过 —— 那正好把「重载协议文件」这个命令变成空操作。
		server.protoResourceLoadState().beginBatch();
		return reloadHandlers(this.messageHandlers);
	}

	/**
	 * 对给定处理器数组逐个重载资源，收集失败。
	 *
	 * <p><b>包内可见</b>：用例用假处理器验证"一个抛异常不影响其余、且失败一定进报告"，
	 * 不需要真起引擎（真起引擎要读 YAML、要 proto 资源路径，测不到失败分支）。
	 *
	 * <p>报告里的 {@code type} 是<b>数组下标</b> —— 处理器表就是按下标 = 消息类型 byte 建的
	 * （见 {@link #_executeOnce()}），所以生产里两者相同；这里不读处理器自己的 {@code type}
	 * 字段，因为它在 {@code engine-api} 里是 {@code protected}，本类读不到。
	 *
	 * @param handlers 处理器表（允许 {@code null} 槽位与 {@code null} 数组）
	 */
	static ResourceReloadReport reloadHandlers(MessageHandler[] handlers) {
		if (handlers == null) {
			return new ResourceReloadReport(0, Collections.<String>emptyList());
		}
		int handlerCount = 0;
		List<String> failures = new ArrayList<String>();
		for (int type = 0; type < handlers.length; type++) {
			MessageHandler messageHandler = handlers[type];
			if (messageHandler == null) continue;
			handlerCount++;
			try {
				messageHandler.reloadResource();
				EngineLogger.defaultLog.info(String.format("<MessageHandlerFactory> reload requestHandler type=%d suc!", type));
			} catch (Throwable t) {
				failures.add("type=" + type + "(" + messageHandler.getClass().getName() + "): " + t);
				EngineLogger.defaultLog.error(String.format("<MessageHandlerFactory> reload requestHandler type=%d occur error!", type), t);
			}
		}
		return new ResourceReloadReport(handlerCount, failures);
	}

}