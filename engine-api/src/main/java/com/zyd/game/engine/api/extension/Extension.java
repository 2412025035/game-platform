package com.zyd.game.engine.api.extension;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.api.message.cmd.CmdUtil;
import com.zyd.game.protobuf.support.Message;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.ListIterator;

/**
 * 业务扩展抽象基类，所有游戏业务模块都继承此类。
 * <p>
 * 我让它作为 {@link Command} 参与服务器生命周期：
 * <ul>
 *   <li>init() - 初始化业务模块（由运行时的 {@code ExtensionManager} 调用）</li>
 *   <li>destroy() - 销毁业务模块</li>
 * </ul>
 * <p>
 * 业务通过 {@link com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest} 注解
 * 声明消息处理方法，由运行时的 {@code CmdRequestDispatcher} 自动注册和分发。
 * <p>
 * 另外提供了 sendCmdPbResponse 等便捷方法，让扩展不必自己拿上下文就能回包。
 * <p>
 * <b>定位</b>：这是「业务扩展方」的入口。我把它刻意做成只依赖 {@link ServerContext} 与契约层类型，
 * 所以写一个扩展<b>不需要</b>依赖运行时模块（Netty 传输 / YAML 配置解析）——
 * 这条边界是我拆 {@code engine-api} 时最先定下的，因为它决定了业务方的编译期依赖面。
 * <p>
 * <b>并发约定</b>：{@code init()} / {@code destroy()} 在生命周期线程上单次调用；
 * 监听方法则在会话串行上下文里被调用（同一会话不会并发）。{@code server} 字段在
 * {@link #setServerContext} 里一次性赋值、此后只读，所以监听方法里可以无锁读它。
 *
 * @see com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest
 */
public abstract class Extension extends Command {

	protected final String simpleClsName;
	protected final int id;
	private final List<Extension> subExtensionList;
	private ServerContext server;
	private Extension parentExtension;

	protected Extension(int id) {
		this.simpleClsName = this.getClass().getSimpleName();
		this.id = id;
		this.subExtensionList = new ArrayList<>();
	}

	/**
	 * 扩展属于扩展阶段，且<b>我把它声明成 final</b>：子类不需要、也不应该改自己的阶段 ——
	 * 扩展之间的相对顺序由配置里的出现顺序决定（运行时的 {@code ExtensionManager} 用的是稳定排序，
	 * 同一阶段保持加入顺序）。让子类能改阶段只会制造「某个扩展偷偷跑到传输层之后启动」这种问题，
	 * 而那种问题的表现是「端口开了但请求没人处理」，与阶段毫无字面联系。
	 */
	@Override
	public final LifecycleStage stage() {
		return LifecycleStage.EXTENSION;
	}

	public void setParentExtension(Extension parentExtension) {
		this.parentExtension = parentExtension;
	}

	/**
	 * 绑定服务器上下文并登记本扩展的监听方法。
	 * <p>
	 * <b>由运行时的 {@code ExtensionManager} 调用，扩展作者不要直接调用</b>：
	 * 重复调用会让同一个方法被重复登记（同一请求被处理多次），而且不会报错。
	 * <p>
	 * 我把它做成 {@code public} 而不是包内可见，是被拆模块逼出来的：调用方在运行时模块的
	 * 不同包里。代价是它出现在业务可见的 API 面上 —— 所以我在这里写死「不要直接调」。
	 * <p>
	 * 子扩展靠反射从字段上找（而不是让业务手工注册），是因为业务写子扩展时的自然写法
	 * 就是「声明一个字段并在 init 里 new」，我不希望他们还要多写一行注册代码。
	 *
	 * @param server 服务器上下文（运行时门面实现）
	 */
	public void setServerContext(ServerContext server) {
		for (Class<?> clazz = this.getClass(); clazz != Extension.class; clazz = clazz.getSuperclass()) {
			for (Field field : clazz.getDeclaredFields()) {
				if (Extension.class.isAssignableFrom(field.getType())) {
					field.setAccessible(true);
					Extension subExtension;
					try {
						subExtension = (Extension) field.get(this);
						if (subExtension != null) {
							this.subExtensionList.add(subExtension);
						}
					} catch (IllegalArgumentException | IllegalAccessException e) {
						EngineLogger.defaultLog.error("<Extension> add sub extension error! parent extension(name:{} id:{})", simpleClsName, id, e);
					}
				}
			}
		}
		this.server = server;
		this.server.registerCmdListeners(this);
		this.server.eventBuses().forEach(eventBus -> {
			eventBus.registerByReflection(this);
		});
		for (Extension subExtension : subExtensionList) {
			subExtension.setServerContext(server);
			subExtension.setParentExtension(this);
		}
	}

	abstract public void init();

	abstract public void destroy();
	
	private String getParentExtensionName() {
		if (parentExtension == null) {
			return null;
		}
		return parentExtension.simpleClsName;
	}

	@Override
	final protected void _executeOnce() throws Throwable {
		EngineLogger.defaultLog.info("<Extension> start init extension(name:{} id:{} parent:{})", simpleClsName, id, getParentExtensionName());
		try {
			init();
		} catch (Throwable t) {
			EngineLogger.defaultLog.error("<Extension> extension(name:{} id:{} parent:{}) init error.", simpleClsName, id, getParentExtensionName(), t);
		}
		for (Extension subExtension : subExtensionList) {
			subExtension.execute();
		}
		EngineLogger.defaultLog.info("<Extension> finish init extension(name:{} id:{} parent:{})", simpleClsName, id, getParentExtensionName());
	}

	@Override
	final protected void _rollbackOnce() {
		EngineLogger.defaultLog.info("<Extension> start destroy extension(name:{} id:{} parent:{})", simpleClsName, id, getParentExtensionName());
		ListIterator<Extension> listIterator = subExtensionList.listIterator(subExtensionList.size());
		while (listIterator.hasPrevious()) {
			Extension subExtension = listIterator.previous();
			subExtension.rollback();
		}
		try {
			destroy();
		} catch (Throwable t) {
			EngineLogger.defaultLog.error("<Extension> extension(name:{} id:{} parent:{}) destroy error.", simpleClsName, id, getParentExtensionName(), t);
		}
		EngineLogger.defaultLog.info("<Extension> finish destroy extension(name:{} id:{} parent:{})", simpleClsName, id, getParentExtensionName());
	}

	public void sendCmdPbResponse(String cmd, Message responseMsg, SessionIdentifier... recipients) {
		CmdUtil.sendCmdPbResponse(server, cmd, responseMsg, recipients);
	}

	public void sendCmdPbResponse(String cmd, Message responseMsg, Collection<? extends SessionIdentifier> recipients) {
		CmdUtil.sendCmdPbResponse(server, cmd, responseMsg, recipients);
	}

}