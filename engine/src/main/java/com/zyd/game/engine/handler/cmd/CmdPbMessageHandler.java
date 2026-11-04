package com.zyd.game.engine.handler.cmd;

import java.util.ArrayList;
import java.util.List;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.message.cmd.CmdResponse;
import com.zyd.game.engine.api.handler.MessageAsynHandler;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.util.PathHelper;
import com.zyd.game.protobuf.support.ProtobufDescriptorPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool;

/**
 * Protobuf扩展消息处理器基类。
 * <p>
 * 继承 {@link MessageAsynHandler}，特化为处理 CmdPb 请求/CmdPb 响应的异步处理器。
 * 子类包括 {@link CmdPbWithSeqMessageHandler}（带序号）和 {@link CmdPbWithoutSeqMessageHandler}（无序号）。
 *
 * <p>
 * <b>proto 资源路径由本类统一持有、统一校验（2026-10-14 上移）</b>：两个子类过去各自读一遍、
 * 各自实现 {@code reloadResource()}，于是"路径没配"这条错误也有两份实现，而且两份都表现为
 * {@code ProtobufDescriptorPool.loadFiles(null)} → {@code new File(null)} → NPE ——
 * 报错里<b>看不出是"少配了一个系统属性"</b>。现在只有这一处：
 * <ul>
 * <li>两个路径<b>只来自系统属性</b>（启动脚本按机器注入，指向构建产物；没有 YAML 键 ——
 * 见 {@link SystemPropertyKeys}）；</li>
 * <li>缺任何一个 → <b>构造期</b>（即引擎启动的 {@code HANDLER} 阶段）抛
 * {@link IllegalStateException}，消息里列出<b>全部</b>缺的键与一个可照抄的
 * {@code -D} 示例。选"启动期可见失败"而不是"打 WARN 跳过加载"：这两个路径是 CmdPb 的
 * <b>前置条件</b>，静默跳过会让服务端起得来、但所有 CmdPb 请求都处理不了 ——
 * 那比"起不来"难查得多。</li>
 * </ul>
 *
 * @param <REQ>  请求类型
 * @param <RESP> 响应类型（必须是 {@link CmdResponse} 的子类）
 * @see CmdPbWithSeqMessageHandler
 * @see CmdPbWithoutSeqMessageHandler
 */
public abstract class CmdPbMessageHandler<REQ, RESP extends CmdResponse> extends MessageAsynHandler<REQ, RESP> {

	/**
	 * 运行时门面。契约基类只持有 {@code ServerContext}，而本族处理器需要读配置、取分发器、
	 * 关会话 —— 这些不在窄接口上，所以这里单独留一个强类型引用，避免每次向下强转。
	 */
	protected final GameServerEngine engine;

	/** Protobuf 描述符集路径（{@code .desc} 文件或目录）；构造期已校验非空。 */
	private final String protoDescSetPath;
	/** Protobuf 消息映射表路径；构造期已校验非空。 */
	private final String protoMappingPath;

	protected CmdPbMessageHandler(byte type, boolean isProtobufInput, GameServerEngine server) {
		super(type, isProtobufInput, server);
		this.engine = server;
		String descSetPath = PathHelper.getPathFromSystemProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
		String mappingPath = PathHelper.getPathFromSystemProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);
		requireProtoPathsConfigured(descSetPath, mappingPath);
		this.protoDescSetPath = descSetPath;
		this.protoMappingPath = mappingPath;
	}

	/**
	 * 启动时加载 Protobuf 描述符与映射表；{@code AdminMessageHandler} 的热重载也走这里。
	 */
	@Override
	public void start() throws Throwable {
		reloadResource();
	}

	@Override
	public void reloadResource() {
		ProtobufDescriptorPool.instance.loadFiles(protoDescSetPath);
		ProtobufMappingPool.instance.loadFiles(protoMappingPath);
	}

	/**
	 * 校验两个 proto 资源路径都已配置；缺任何一个就抛，消息里<b>列出全部</b>缺的键。
	 * <p>
	 * <b>为什么在构造期抛</b>：构造发生在 {@code MessageHandlerFactory} 的 {@code HANDLER} 阶段，
	 * 也就是"启动期"；再晚（等到第一条 CmdPb 请求进来）就把配置错误伪装成业务故障了。
	 * <p>
	 * 判据（谁在什么情况下会踩到）：<b>没按启动脚本注入这两个 {@code -D} 就直接启动</b> ——
	 * 改造前表现为 `new File(null)` 的 NPE，堆栈指向 {@code ProtobufDescriptorPool}，
	 * 看不出是配置缺失。
	 */
	private static void requireProtoPathsConfigured(String descSetPath, String mappingPath) {
		List<String> missing = new ArrayList<String>(2);
		if (descSetPath == null || descSetPath.trim().isEmpty()) {
			missing.add(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
		}
		if (mappingPath == null || mappingPath.trim().isEmpty()) {
			missing.add(SystemPropertyKeys.PROTO_MAPPING_PATH);
		}
		if (missing.isEmpty()) {
			return;
		}
		throw new IllegalStateException("<CmdPbMessageHandler> 启动所需的 proto 资源路径未配置：" + missing
				+ "。这两个键只来自系统属性（启动脚本按机器注入），例如 -D"
				+ SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH + "=<描述符集路径>。"
				+ "这里不跳过加载：CmdPb 处理器缺了它反序列化不了任何请求，"
				+ "静默降级会让服务端起得来、却处理不了任何 CmdPb 消息。");
	}
}
