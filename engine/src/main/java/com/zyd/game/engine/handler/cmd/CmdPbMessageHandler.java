package com.zyd.game.engine.handler.cmd;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.handler.MessageAsynHandler;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.message.cmd.CmdResponse;
import com.zyd.game.engine.api.session.SessionCloseReason;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.handler.ProtoResourceLoadState;
import com.zyd.game.engine.util.PathHelper;
import com.zyd.game.protobuf.support.ProtoResourceConsistency;
import com.zyd.game.protobuf.support.ProtobufDescriptorPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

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
 * <p>
 * <b>每个属性可以用 {@code ;} 给多个路径（2026-11-23 加）</b>：外部工程产出的协议资源
 * 与本工程自有的协议资源（{@code game-platform/proto/} 下的 {@code .ds} 与映射 {@code .xml}）
 * 放在不同目录，而两边都要能被 CmdPb 解析到。
 * <ul>
 *   <li>多个路径必须<b>一次性</b>交给同一次 {@code loadFiles} 调用：描述符池是
 *       <b>整体替换</b>语义（每次调用都会丢掉上一批），分两次调用的表现是"先加载的协议消失、
 *       映射还在"，症状是 {@code cmd 查得到类名、建消息却报 type not exist}；</li>
 *   <li>分隔符只用 {@code ;}，不用 {@code ,}：Windows 的路径里逗号比斜杠常见得多；</li>
 *   <li>空段（{@code a;;b}、首尾多写的分号）会被忽略，不算配置错误。</li>
 * </ul>
 *
 * @param <REQ>  请求类型
 * @param <RESP> 响应类型（必须是 {@link CmdResponse} 的子类）
 * @see CmdPbWithSeqMessageHandler
 * @see CmdPbWithoutSeqMessageHandler
 */
public abstract class CmdPbMessageHandler<REQ, RESP extends CmdResponse> extends MessageAsynHandler<REQ, RESP> {

	/**
	 * 「关掉一条非法请求的会话」这一个动作（backlog 15 第五片，2026-12-11）。
	 * <p>
	 * 我<b>不</b>再持有 {@code GameServerEngine}：本族三个处理器里只有
	 * {@link CmdPbWithSeqMessageHandler} 真的用到引擎，且<b>只用一次</b> ——
	 * 序号不匹配时 {@code getTransportManager().closeSessionAsyn(...)}。
	 * 持有整个引擎意味着处理器构造完之后仍然拖住运行时门面（含 Netty 与配置），
	 * 用例也就无法在没有引擎的情况下构造它；这里只留<b>动作</b>，
	 * 「取链」集中在下面那个 3 参构造器里的一行。
	 * <p>
	 * 参数类型是 {@link SessionIdentifier} 而不是 {@code Session}：关闭只需要标识。
	 */
	protected final Consumer<SessionIdentifier> closeIllegalSession;

	/** Protobuf 描述符集路径（{@code .desc} 文件或目录）；构造期已校验非空。 */
	private final String protoDescSetPath;
	/** Protobuf 消息映射表路径；构造期已校验非空。 */
	private final String protoMappingPath;

	/**
	 * 本引擎的 proto 资源批次去重状态（P0-6）：两个 CmdPb 处理器读同一批路径时，
	 * 一个批次只让第一个真正加载。见 {@link ProtoResourceLoadState}。
	 */
	private final ProtoResourceLoadState protoResourceLoadState;

	/**
	 * 反射入口：{@link com.zyd.game.engine.handler.MessageHandlerFactory} 按 {@code (byte, boolean, GameServerEngine)}
	 * 精确查找构造器，<b>这个签名不能改</b>。它只负责「从引擎上取两个能力」，然后委托给下面。
	 */
	protected CmdPbMessageHandler(byte type, boolean isProtobufInput, GameServerEngine server) {
		this(type, isProtobufInput, server, server.protoResourceLoadState(),
			session -> server.getTransportManager().closeSessionAsyn(session, SessionCloseReason.ILLEGAL_REQUEST, 0));
	}

	/**
	 * 真正的构造实现：{@code server} 只用于 {@code super(...)} 与回包（它是 {@code ServerContext}），
	 * proto 批次去重状态与「关非法会话」动作由参数显式注入 —— 用例因此可以在<b>没有引擎</b>的
	 * 情况下构造处理器，这两个能力的来源在构造处也一目了然。
	 */
	CmdPbMessageHandler(byte type, boolean isProtobufInput, ServerContext server,
		ProtoResourceLoadState protoResourceLoadState, Consumer<SessionIdentifier> closeIllegalSession) {
		super(type, isProtobufInput, server);
		this.protoResourceLoadState = protoResourceLoadState;
		this.closeIllegalSession = closeIllegalSession;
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

	/**
	 * 重载描述符集与映射表，然后立刻做一次一致性自检。
	 *
	 * <p><b>为什么要自检</b>：两个池的重载语义相反（描述符整体替换、映射累积），
	 * 协议里删掉一个消息后重载，映射会指向不存在的类型，而<b>两个池都报"加载成功"</b> ——
	 * 症状要等到那条 cmd 的请求进来才出现。这里在重载后立刻把不一致打成 WARN，
	 * 让它在部署当时就可见（见 {@link ProtoResourceConsistency}）。
	 *
	 * <p><b>为什么只告警不清理</b>：清理会让"映射表比协议旧"这个部署错误被悄悄修好，
	 * 下一次改协议仍然踩同一脚。
	 */
	@Override
	public void reloadResource() {
		// P0-6：带序号 / 不带序号两个 CmdPb 处理器读的是同一批路径。同一批次里只让第一个真正加载，
		// 其余直接返回 —— 否则「启动一次」与「reload_proto 一次」都会把整份描述符集/映射表解析两遍。
		// 批次由 MessageHandlerFactory 在启动与每次 reload 开始时重置。
		if (!protoResourceLoadState.tryClaim(protoResourceKey())) {
			return;
		}
		// 多个路径必须一次性交给同一次 loadFiles：描述符池是整体替换语义，
		// 分两次调用的表现是「先加载的协议消失、映射还在」（见类注释）。
		ProtobufDescriptorPool.instance.loadFiles(splitPaths(protoDescSetPath));
		ProtobufMappingPool.instance.loadFiles(splitPaths(protoMappingPath));
		ProtoResourceConsistency.Report report = ProtoResourceConsistency.check();
		if (report.danglingCount() > 0) {
			EngineLogger.defaultLog.warn("<CmdPbMessageHandler> 协议资源已重载，但映射表里有 {} 条 cmd "
					+ "指向不存在的消息（描述符池是整体替换、映射池是累积，协议删了消息而映射还留着）：{}。"
					+ "这些 cmd 的请求会报 type not exist；处理办法是重新生成映射表，不要指望重载能清掉它们。",
					report.danglingCount(), report.summary());
		}
	}

	/**
	 * 本处理器的 proto 资源标识：描述符集路径 + 映射表路径。
	 * <p>
	 * 两个 CmdPb 处理器（带序号 / 不带序号）从同一组系统属性读路径，所以它们的 key 相同 ——
	 * 这正是去重成立的前提。若将来允许它们配不同路径，key 不同、各自加载，语义仍然正确。
	 */
	private String protoResourceKey() {
		return protoDescSetPath + '\u0000' + protoMappingPath;
	}

	/**
	 * 把一个（可能是多路径的）配置值拆成路径数组。
	 *
	 * <p>分隔符只用 {@code ;}：Windows 的路径里逗号比斜杠常见得多，用逗号拆会把
	 * {@code D:\a,b\x.ds} 拆坏。空段忽略 —— 首尾多写一个分号不该让服务起不来。
	 *
	 * @return 至少一个元素（调用方已在构造期校验过非空；这里只负责拆分与去空白）
	 */
	static String[] splitPaths(String raw) {
		if (raw == null) {
			return new String[0];
		}
		List<String> paths = new ArrayList<String>(2);
		for (String part : raw.split(";")) {
			String trimmed = part.trim();
			if (!trimmed.isEmpty()) {
				paths.add(trimmed);
			}
		}
		return paths.toArray(new String[0]);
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
