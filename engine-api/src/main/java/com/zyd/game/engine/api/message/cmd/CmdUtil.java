package com.zyd.game.engine.api.message.cmd;

import com.zyd.game.protobuf.support.Message;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.session.SessionIdentifier;

import java.util.Arrays;
import java.util.Collection;

/**
 * 扩展消息工具类，提供发送 Protobuf 响应的便捷静态方法。
 * <p>
 * <b>我为什么让它只是一层薄转发</b>：选响应帧格式（带 / 不带序号）与组帧都在运行时的
 * {@link ServerContext#sendCmdPbResponse} 里完成 —— 本类只把可变参数转成集合，
 * 好让调用点写起来更短。我把它留在契约层的意义是：调用方（扩展）不必自己拼集合，
 * 也不必认识运行时的处理器工厂与传输管理器。
 * <p>
 * 我最初让本类自己读配置、自己挑响应类型，结果是它必须依赖运行时的配置类与处理器工厂 ——
 * 一个「编解码工具」被迫认识整个运行时。改成薄转发之后，这份知识只在运行时存在一份。
 *
 * @see ServerContext#sendCmdPbResponse(String, Message, Collection)
 */
public class CmdUtil {

	/**
	 * 发送一条扩展 Protobuf 响应给若干会话（可变参数入口）。我加这个重载，是为了调用点少写一次 {@code Arrays.asList}。
	 *
	 * @param server      服务器上下文
	 * @param cmd         命令字
	 * @param responseMsg Protobuf 消息体
	 * @param recipients  接收会话（可多个）
	 */
	public static void sendCmdPbResponse(ServerContext server, String cmd, Message responseMsg, SessionIdentifier... recipients) {
		server.sendCmdPbResponse(cmd, responseMsg, Arrays.asList(recipients));
	}

	/**
	 * 上面那个方法的集合入口。我在广播场景用它，避免为每个接收者各调一次。
	 *
	 * @param server      服务器上下文
	 * @param cmd         命令字
	 * @param responseMsg Protobuf 消息体
	 * @param recipients  接收会话集合
	 */
	public static void sendCmdPbResponse(ServerContext server, String cmd, Message responseMsg, Collection<? extends SessionIdentifier> recipients) {
		server.sendCmdPbResponse(cmd, responseMsg, recipients);
	}
}