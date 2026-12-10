package com.zyd.game.gameserver.admin;

import java.util.Objects;

import com.zyd.game.gameserver.compat.AdminSupport;

/**
 * 一条管理命令的处理者：只做「读参数 → 调业务 → 回一条应答」。
 *
 * <p><b>为什么不直接依赖某个引擎</b>：管理通道有两个入口（外部 {@link AdminExtension} 与
 * 自有 {@link EngineAdminExtension}），它们的基类与注解都不同，但<b>命令处理本身是同一份代码</b>。
 * 所以这里只依赖 engine-api 的事件类型，回包与运行信息走 {@link AdminSupport} 端口。
 *
 * <p><b>端口怎么装</b>：{@link #installAdminSupport} 由两个扩展在 {@code init()} 里各调一次，
 * <b>只允许一次</b>（装过再装抛异常）。默认是外部实现 —— 与改造前行为完全一致。
 *
 * <p><b>为什么 {@code sendAdminResponse} 不是 final</b>：唯一原因是让用例能截获应答
 * （外部引擎的全局单例在用例里起不来）。生产代码不要覆写它，否则应答会绕开端口。
 *
 * <p><b>并发</b>：管理命令在会话 lane 上执行（同一会话串行、不同会话并行），
 * 所以处理器实例会被多个会话共用；{@code support} 是 {@code volatile}，安装只发生在启动期。
 */
abstract class AdminHandler {

	public final String description;

	/** 管理通道的引擎侧能力（回包 + 运行信息）。安装前是 {@link AdminSupport#NOT_INSTALLED}。 */
	private static volatile AdminSupport support = AdminSupport.NOT_INSTALLED;

	public AdminHandler(String description) {
		super();
		this.description = description;
	}

	/**
	 * 由组合根在启动期安装管理通道的引擎侧能力（只允许一次）。
	 *
	 * @throws IllegalStateException 已经安装过
	 */
	static void installAdminSupport(AdminSupport adminSupport) {
		Objects.requireNonNull(adminSupport, "adminSupport");
		if (support != AdminSupport.NOT_INSTALLED) {
			throw new IllegalStateException("<AdminHandler> 管理通道能力已安装过，不允许运行期替换");
		}
		support = adminSupport;
	}

	/** 管理通道的引擎侧能力（给各处理器用）。 */
	static AdminSupport support() {
		return support;
	}

	protected void init() {
	}
	
	protected void destroy() {
	}

	/**
	 * 处理一条管理命令。
	 *
	 * <p>事件类型是 engine-api 的 {@code AdminRequestEvent}（字段 {@code session}/{@code user}/
	 * {@code cmd}/{@code cmdArgs} 与外部那份逐一对应）。外部入口在订阅处把外部事件转成一个，
	 * 所以处理器方法体不用改。
	 */
	abstract public void handleEvent(com.zyd.game.engine.api.session.AdminRequestEvent event) throws Throwable;

	/**
	 * 把应答发回给发起命令的会话。
	 *
	 * <p>参数类型是 engine-api 的 {@code Session}：管理命令只发一条应答，但外部引擎的
	 * {@code sendAdminResponse} 要的是<b>会话</b>（不是裸标识），所以端口收会话而不是标识 ——
	 * 收标识的话外部实现就只能靠「适配器拆回 delegate」这一条路，而 `User` 那种双身份对象
	 * 没有外部会话可拆，会抛异常。
	 */
	protected void sendAdminResponse(int resultCode, String resultDescription,
			com.zyd.game.engine.api.session.Session session) {
		support().sendResponse(resultCode, resultDescription, session);
	}
}
