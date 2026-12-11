package com.zyd.game.engine.handler.admin;

import com.zyd.game.base.util.Digests;
import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.handler.MessageAsynHandler;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.message.MessageCreator;
import com.zyd.game.engine.api.message.admin.AdminRequest;
import com.zyd.game.engine.api.message.admin.AdminResponse;
import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.SessionCloseReason;
import com.zyd.game.engine.config.EngineConfigYaml;
import com.zyd.game.engine.handler.ResourceReloadReport;
import com.zyd.game.engine.message.admin.AdminMessageCreator;

import java.util.regex.Pattern;

/**
 * 管理员消息处理器，处理GM/admin命令请求。
 * <p>
 * 处理流程：验证IP权限 → 验证用户名密码 → 解析命令 → 发布 {@link AdminRequestEvent} → 返回执行结果。
 * <p>
 * <b>执行位置</b>：继承 {@link MessageAsynHandler}，整条流程（反序列化 + 身份校验 + 命令执行）
 * 都在 {@code SessionRequestLane} 里按会话串行执行。
 * <p>
 * <b>为什么校验也放进去</b>（而不是像过去那样留在 IO 线程）：校验会写会话状态
 * （{@code recipient.setValidated()}），失败时还会关会话；留在 IO 线程就会与同一会话
 * 正在执行的业务消息并发，"管理命令改状态、业务消息同时读"这类竞态又回来了。
 * 放进同一个 actor 邮箱后，管理命令与业务消息严格按到达顺序串行。
 * <p>
 * <b>代价</b>：管理命令要排在会话已积压的业务消息之后处理；且反序列化失败从
 * "IO 线程抛异常触发 exceptionCaught 关会话"变成"在 lane 内被捕获并记日志"，
 * 与 CmdPb 异步处理器一致（统一成同一条路径的必然结果）。
 * <p>
 * <b>历史</b>：本类曾经把命令投到自己的专用单线程上执行，
 * 结果是管理命令与同会话业务消息可以并发。那个线程与 {@code ThreadUsageTracker} 里的对应记录
 * 已一并删除，见 {@code game-platform/engine/copilot-instructions.md} 第五节。
 * <p>
 * <b>两个通道都 fail-closed（2026-10-13 起）</b>：
 * <ul>
 * <li><b>普通 admin</b>：{@code admin.accessibleIpRegex} / {@code admin.user} /
 * {@code admin.password} 三者只要有一个没配，<b>一律拒绝</b>
 * （回 {@code UNACCESSIBLE_IP} + 描述 {@code ADMIN_NOT_CONFIGURED}，构造期打 WARN）。</li>
 * <li><b>superAdmin</b>：{@code admin.superUserMd5} / {@code admin.superPasswordMd5} 两者没配齐，
 * <b>该通道直接禁用</b>（构造期打 WARN）。</li>
 * </ul>
 * 判据：配置缺失时"放开所有"才是危险方向。
 * <p>
 * <b>为什么两个都改成 fail-closed</b>：① 过去这里直接 {@code Pattern.compile(null)} 抛 NPE，
 * 而处理器表由 {@link com.zyd.game.engine.handler.EMessageHandler} 决定（ADMIN 一定会被构造），
 * 于是<b>任何配置都启动不了</b>；② 更糟的是，superAdmin 的凭据曾是<b>硬编码在源码里的两个 MD5</b>
 * —— 任何读到源码的人都能拿到一个绕过 IP 白名单、还能执行 {@code shutdown} / {@code reload_*}
 * 的后门，而普通 admin 的三个键因为 {@code getConfigValueByKey} 的 switch 里没有它们而<b>永远读不到</b>，
 * 即"后门永远可用、正门永远不可用"。现在两者都由 {@code admin} 配置段驱动
 * （{@code handler.yaml}，可被同名工作区文件覆盖），且都没配就都关着。
 */
public class AdminMessageHandler extends MessageAsynHandler<AdminRequest, AdminResponse> {

	private final Pattern accessiableIPRegex;
	private final String user;
	private final String password;
	/** 普通 admin 通道是否配置齐；未配齐时一律拒绝（见 {@link #checkAdminIdentity}）。 */
	private final boolean adminConfigured;
	/** superAdmin 通道的账号 MD5（小写十六进制）；{@code null} = 没配。 */
	private final String superUserMd5;
	/** superAdmin 通道的口令 MD5（小写十六进制）；{@code null} = 没配。 */
	private final String superPasswordMd5;
	/** superAdmin 通道是否配置齐；未配齐时<b>禁用</b>该通道（fail-closed，见 {@link #isSuperAdministrator}）。 */
	private final boolean superAdminConfigured;
	/**
	 * 管理命令用到的引擎能力（窄视图，见 {@link AdminRuntimeView}）。
	 * <p>
	 * <b>为什么不直接持有 {@code GameServerEngine}</b>：本类真正用到的只有五项（关会话 / 事件总线 /
	 * 重载资源 / 读配置 / 关服），持有整个引擎会让用例先起引擎才能测凭据判定。
	 */
	private final AdminRuntimeView runtime;

	/**
	 * 反射构造入口，<b>签名不能改</b>：{@code MessageHandlerFactory.createInstance} 按
	 * {@code (byte, boolean, GameServerEngine)} 查构造器（对所有处理器统一），改了会在启动期
	 * 变成 {@code NoSuchMethodException}。
	 * <p>
	 * 它只做一件事：把引擎包成 {@link AdminRuntimeView}，然后交给
	 * {@link #AdminMessageHandler(byte, boolean, ServerContext, AdminRuntimeView)}。
	 */
	protected AdminMessageHandler(byte type, boolean isProtobufInput, GameServerEngine server) {
		this(type, isProtobufInput, server, AdminRuntimeView.of(server));
	}

	/**
	 * 真正的构造实现：{@code server} 只用于回包（{@code ServerContext.sendResponse}），
	 * 其余能力全部来自 {@code runtime}。用例可以直接用假视图构造，不必起引擎。
	 */
	AdminMessageHandler(byte type, boolean isProtobufInput, ServerContext server, AdminRuntimeView runtime) {
		super(type, isProtobufInput, server);
		this.runtime = runtime;
		EngineConfigYaml.AdminConfig admin = runtime.getConfig().getAdminConfig();
		String ipRegex = admin == null ? null : admin.getAccessibleIpRegex();
		this.accessiableIPRegex = (ipRegex == null || ipRegex.trim().isEmpty()) ? null : Pattern.compile(ipRegex);
		this.user = blankToNull(admin == null ? null : admin.getUser());
		this.password = blankToNull(admin == null ? null : admin.getPassword());
		this.adminConfigured = this.accessiableIPRegex != null && this.user != null && this.password != null;
		this.superUserMd5 = blankToNull(admin == null ? null : admin.getSuperUserMd5());
		this.superPasswordMd5 = blankToNull(admin == null ? null : admin.getSuperPasswordMd5());
		this.superAdminConfigured = this.superUserMd5 != null && this.superPasswordMd5 != null;
		if (!this.adminConfigured) {
			// 未配齐就"禁用普通 admin"，而**不是**"放开所有"：配置缺失时放开才是危险方向。
			// 这同时修掉一个启动阻塞：过去 Pattern.compile(null) 直接抛 NPE，而处理器表由
			// EMessageHandler 枚举决定（ADMIN 一定会被构造），于是**任何配置都起不来**。
			EngineLogger.defaultLog.warn("<AdminMessageHandler> admin.accessibleIpRegex / admin.user / admin.password "
					+ "未配齐，普通 admin 请求一律拒绝。");
		}
		if (!this.superAdminConfigured) {
			// 2026-10-13 起 superAdmin 也 fail-closed：过去它的凭据是**硬编码在源码里的两个 MD5**，
			// 绕过 IP 白名单与配置文件里的账号密码，且能执行 shutdown / reload_*。
			// 现在没配就是禁用（而不是"沿用内置默认"）—— 与普通 admin 同一条判据。
			EngineLogger.defaultLog.warn("<AdminMessageHandler> admin.superUserMd5 / admin.superPasswordMd5 "
					+ "未配齐，superAdmin 通道已禁用（过去是源码里的硬编码凭据，已移除）。");
		}
	}

	/** 空串按"没配"处理（YAML 里写 `user: ""` 与不写等价）。 */
	private static String blankToNull(String value) {
		return value == null || value.trim().isEmpty() ? null : value.trim();
	}

	@Override
	protected MessageCreator<AdminRequest, AdminResponse> newRequestMessageConverter(byte type, boolean isProtobufInput, ServerContext server) {
		return new AdminMessageCreator(isProtobufInput);
	}

	@Override
	public void _handleRequest(AdminRequest request, Session recipient, int inByteNum) {
		if (!isSuperAdministrator(request) && !checkAdminIdentity(request, recipient)) { // 注意逻辑判断的顺序
			runtime.closeSession(recipient, SessionCloseReason.ILLEGAL_ADMIN, 10);
			return;
		}
		recipient.setValidated();
		EngineLogger.defaultLog.info("Welcome administrator(user={},cmd={},args={},superAdmin={}).", request.getUser(), request.getCmd(), request.getCmdArgs(), request.isSuperAdministrator());
		// 直接在 lane 的串行上下文里执行；异常在这里统一处理，避免一条坏命令把整个 actor 邮箱的
		// 后续消息带停（框架本身也会兜底，但这里能带上 user/cmd/args 便于定位）。
		try {
			_handleRequest(request, recipient);
		} catch (Throwable t) {
			EngineLogger.defaultLog.error("<AdminRequestHandler> handle admin request(user={},cmd={},args={}) error. ", request.getUser(), request.getCmd(),
					request.getCmdArgs(), t);
		}
	}

	private void _handleRequest(AdminRequest request, Session recipient) {
		EngineLogger.defaultLog.info("Administrator(user={}) invoke cmd(cmd={},args={}).", request.getUser(), request.getCmd(), request.getCmdArgs());
		switch (request.getCmd()) {
			// 预支的命令处理
			case "shutdown":
			case "stop":
				handleShutdown(recipient);
				break;
			case "reload_ip_block_file":
				handleReloadIPBlockFile(recipient);
				break;
			case "reload_ip_white_file":
				handleReloadIPWhiteFile(recipient);
				break;
			case "reload_proto":
				handleReloadProto(recipient);
				break;
			default:
				// 事件抛出
				runtime.getSessionCommonEventBus().post(new AdminRequestEvent(recipient, user, request.getCmd(), request.getCmdArgs()));
				break;
		}
	}

    /**
     * {@code reload_proto}：重载全部处理器的协议资源（CmdPb 族真正干活的是
     * {@code ProtobufDescriptorPool} + {@code ProtobufMappingPool}）。
     *
     * <p><b>应答按真实结果给</b>（2026-11-20 改）：过去这里无条件回 {@code SUCCESS}，
     * 于是"协议文件坏了、一个都没装上"与"全部装上"在 GM 眼里一模一样 ——
     * 而这两种情况下一条 CmdPb 请求的结果完全不同（后者正常、前者全部报 type not exist）。
     * 现在失败回 {@link AdminResultCode#EXECUTE_FAIL}，正文是
     * {@link ResourceReloadReport#summary()}（参与个数 + 失败明细）。
     */
    private void handleReloadProto(Session recipient) {
		ResourceReloadReport report = runtime.reloadResources();
		if (report.isSuccess()) {
			sendAdminResponse(recipient, AdminResultCode.SUCCESS, report.summary());
		} else {
			sendAdminResponse(recipient, AdminResultCode.EXECUTE_FAIL, report.summary());
		}
    }

    /**
     * 凭据是否是 superAdmin —— <b>不看会话</b>，所以没有 {@code session} 形参。
     * <p>
     * 2026-10-26 核对后删掉了原来的 {@code Session} 形参：方法体从来没读过它。
     * 它当初与 {@link #checkAdminIdentity(AdminRequest, Session)} 成对出现（那个方法<b>要</b>会话，
     * 因为它会在拒绝时就地回一条应答），于是两个签名看起来对称 —— 但 superAdmin 失败时
     * <b>不</b>回包，只是让调用方继续走 {@code checkAdminIdentity}，由后者统一报告。
     * 所以那个形参不是"给将来预留的口子"，而是对称写法的残留。
     * <p>
     * 判据：一个形参如果没有任何"将来会用到"的具体场景（这里连场景都描述不出来），
     * 留着只会让调用方以为"传错了会话会有区别"。
     */
    private boolean isSuperAdministrator(AdminRequest request) {
		if (!matchesSuperCredentials(request.getUser(), request.getPassword())) {
			return false;
		}
		request.setSuperAdministrator(true);
		return true;
	}

	/**
	 * 给定凭据是否匹配配置里的 superAdmin（比对 MD5）。
	 * <p>
	 * <b>fail-closed</b>：未配 {@code admin.superUserMd5} / {@code admin.superPasswordMd5} 时恒返回
	 * {@code false} —— 也就是说"没配"等于"这条通道不存在"，而不是"沿用某个内置凭据"。
	 * 过去这里比对的是<b>写死在源码里的两个 MD5</b>：任何读到源码的人都能拿到一个
	 * 绕过 IP 白名单、且能执行 {@code shutdown} / {@code reload_*} 的后门。2026-10-13 移除。
	 * <p>
	 * <b>包内可见</b>（不是 private）：{@code AdminMessageHandlerTest} 直接验证这条判定
	 * （不需要造 Session、也不起服务器）。
	 */
	boolean matchesSuperCredentials(String user, String password) {
		if (!superAdminConfigured || user == null || password == null) {
			return false;
		}
		return superUserMd5.equalsIgnoreCase(Digests.md5UnpaddedHex(user))
				&& superPasswordMd5.equalsIgnoreCase(Digests.md5UnpaddedHex(password));
	}

	/** superAdmin 通道是否配置齐（包内可见：测试与构造期告警都用它）。 */
	boolean isSuperAdminConfigured() {
		return superAdminConfigured;
	}

	/** 普通 admin 通道是否配置齐（包内可见：测试用）。 */
	boolean isAdminConfigured() {
		return adminConfigured;
	}

	private boolean checkAdminIdentity(AdminRequest request, Session session) {
		if (!adminConfigured) {
			// 未配置 = 禁用普通 admin（不是"允许所有"）：理由见构造器里的说明。
			EngineLogger.defaultLog.info("Illegal administrator(user={},cmd={},args={}), admin not configured.",
					request.getUser(), request.getCmd(), request.getCmdArgs());
			sendAdminResponse(session, AdminResultCode.UNACCESSIBLE_IP, "ADMIN_NOT_CONFIGURED");
			return false;
		}
		if (!accessiableIPRegex.matcher(session.getIP()).matches()) {
			sendAdminResponse(session, AdminResultCode.UNACCESSIBLE_IP, "UNACCESSIBLE_IP");
			EngineLogger.defaultLog.info("Illegal administrator(user={},cmd={},args={}), unaccessible ip.", request.getUser(), request.getCmd(), request.getCmdArgs());
			return false;
		}
		if (!user.equals(request.getUser())) {
			EngineLogger.defaultLog.info("Illegal administrator(user={},cmd={},args={}), not exist user.", request.getUser(), request.getCmd(), request.getCmdArgs());
			sendAdminResponse(session, AdminResultCode.USER_NOT_EXIST, "USER_NOT_EXIST");
			return false;
		}
		if (!password.equals(request.getPassword())) {
			EngineLogger.defaultLog.info("Illegal administrator(user={},cmd={},args={}), password wrong.", request.getUser(), request.getCmd(), request.getCmdArgs());
			sendAdminResponse(session, AdminResultCode.WRONG_PASSWORD, "WRONG_PASSWORD");
			return false;
		}
		return true;
	}

	private void sendAdminResponse(Session session, int resultCode, String resultDescription) {
		AdminResponse response = this.messageCreator.createResp();
		response.setResultCode(resultCode).setResultDescription(resultDescription);
		server.sendResponse(response, session);
	}

	private void handleShutdown(Session session) {
		sendAdminResponse(session, AdminResultCode.SUCCESS, "SUCCESS");
		runtime.shutdown();
	}

	private void handleReloadIPWhiteFile(Session recipient) {
		runtime.getConfig().getIpWhiteListConfig().reload();
		sendAdminResponse(recipient, AdminResultCode.SUCCESS, "SUCCESS");
	}

	private void handleReloadIPBlockFile(Session recipient) {
		runtime.getConfig().getIpBlockListConfig().reload();
		sendAdminResponse(recipient, AdminResultCode.SUCCESS, "SUCCESS");
	}
}