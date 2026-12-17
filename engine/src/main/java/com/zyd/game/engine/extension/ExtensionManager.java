package com.zyd.game.engine.extension;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.util.EnumMap;

import com.zyd.game.engine.core.ListCommand;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.extension.ExtensionObserver;
import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.extension.ExtensionFactoryConfig.ExtensionConfig;
import com.zyd.game.engine.extension.request.CmdRequestDispatcher;
import com.zyd.game.engine.api.extension.request.CmdRequestType;

/**
 * 扩展模块管理器，负责加载和管理所有业务 {@link Extension} 及其 {@link ExtensionObserver}。
 * <p>
 * 作为 {@link ListCommand} 参与服务器生命周期：
 * <ol>
 *   <li>启动前：创建 ExtensionObserver，调用 beforeExtensionsInit()</li>
 *   <li>启动中：根据配置反射创建各 Extension 实例并依次初始化</li>
 *   <li>启动后：调用 ExtensionObserver.affterExtensionsInit()</li>
 *   <li>关闭时：逆序回滚，通知 ExtensionObserver</li>
 * </ol>
 * <p>
 * 同时为每种 {@link CmdRequestType} 维护独立的 {@link CmdRequestDispatcher}，
 * Extension 初始化时自动注册其 @ListenCmdPbRequest 标注的方法到分发器。
 *
 * @see Extension
 * @see ExtensionObserver
 * @see CmdRequestDispatcher
 */
public class ExtensionManager extends ListCommand {

	private final GameServerEngine server;
	private ExtensionObserver extensionObserver;
	private final EnumMap<CmdRequestType, CmdRequestDispatcher> requestDispatcherMap = new EnumMap<>(CmdRequestType.class);

	public ExtensionManager(GameServerEngine server) {
		this.server = server;
		for (CmdRequestType type : CmdRequestType.values()) {
			requestDispatcherMap.put(type, new CmdRequestDispatcher(type));
		}
	}

	/**
	 * 本命令链整体占据扩展阶段（它是被当作**普通命令**放进引擎命令链的，
	 * 必须覆盖 {@link ListCommand} 的默认值 {@link LifecycleStage#COMPOSITE}）。
	 */
	@Override
	public LifecycleStage stage() {
		return LifecycleStage.EXTENSION;
	}

	@Override
	protected void _beforeExecuteOnce() throws Throwable {
		ExtensionFactoryConfig config = ExtensionFactoryConfig.fromYaml(server.getConfig().getExtensionFactoryYaml());
		// 根据配置加载ExtensionObserver
		this.extensionObserver = createExtensionObserverInstance(config.extensionObserverClassName);
		this.extensionObserver.beforeExtensionsInit();
		// 根据配置加载Extension
		// 【不在这里 catch】（P0-4，2026-12-04）：过去某个扩展构造失败只打一条 error 就继续，
		// 于是服务照常"起来了"，但发往这个扩展的 cmd 全部查无处理器 —— 失败模式是「业务静默不可用」。
		// 现在让异常带着 id / 类名 / 根因抛出去：命令链回滚、启动失败，端口也不会对外。
		for (ExtensionConfig extensionConfig : config.extensionConfigList) {
			Extension extension = createExtensionInstance(extensionConfig.className, extensionConfig.id);
			extension.setServerContext(server);
			addCommand(extension);
		}
	}

	@Override
	protected void _afterExecuteOnce() throws Throwable {
		this.extensionObserver.affterExtensionsInit();
	}

	@Override
	protected void _beforeRollbackOnce() {
		if (this.extensionObserver != null) {
			this.extensionObserver.beforeExtensionsDestroy();
		}
	}

	@Override
	protected void _afterRollbackOnce() {
		if (this.extensionObserver != null) {
			this.extensionObserver.afterExtensionsDestroy();
		}
	}

	public CmdRequestDispatcher getRequestDispatcher(CmdRequestType type) {
		return requestDispatcherMap.get(type);
	}

	/**
	 * 给所有类型的分发器安装同一个请求守卫（启动期一次）。
	 *
	 * <p>守卫是引擎级端口，业务侧（风控）实现它；引擎只负责在分发前调用。
	 */
	public void setRequestGuard(com.zyd.game.engine.api.extension.request.CmdRequestGuard guard) {
		requestDispatcherMap.values().forEach(requestDispatcher -> requestDispatcher.setGuard(guard));
	}

	public void addListeners(Object instance) {
		requestDispatcherMap.values().forEach(requestDispatcher -> {
			requestDispatcher.addListeners(instance);
		});
	}

	@SuppressWarnings("unchecked")
	private static <T> T createExtensionObserverInstance(String className) throws Throwable {
		if (className == null || className.trim().isEmpty()) {
			// 未配置必须回退到默认空操作观察者：Class.forName(null) 会抛 NPE，而
			// _beforeExecuteOnce 没有捕获它 → 整条命令链回滚 → 现象是"服务器起不来，
			// 只看到一句 NullPointerException 指向 Class.forName"（与 ServerObserverManager
			// 未配置观察者时的处置一致）。ExtensionFactoryConfig 的字段注释本来就写着
			// "未配置时用默认空操作观察者"，这里把代码补成与它一致。
			return (T) new DefaultExtensionObserver();
		}
		Class<?> clazz = Class.forName(className);
		Constructor<?> constructor = clazz.getDeclaredConstructor();
		constructor.setAccessible(true);
		return (T) constructor.newInstance();
	}

	/**
	 * 按配置创建单个扩展实例。
	 * <p>
	 * <b>失败语义：一律抛，且带定位</b>（P0-4，2026-12-04）。过去这里把
	 * {@code InvocationTargetException} 原样往上带，而它的 {@code getMessage()} 是 {@code null}
	 * （与 {@code MessageHandlerFactory} 修过的是同一个坑）—— 控制台上只会出现一句没有内容的异常。
	 * 现在拆出根因，并在消息里给出「哪个 id、哪个类、需要什么构造签名」。
	 *
	 * @param className 配置里的全限定类名（不能为空白）
	 * @param id        配置里的扩展 id
	 * @return 扩展实例（非 {@code null}）
	 * @throws IllegalStateException 类不存在 / 缺 {@code (int)} 构造器 / 构造器抛异常
	 */
	@SuppressWarnings("unchecked")
	private static <T> T createExtensionInstance(String className, int id) throws Throwable {
		if (className == null || className.trim().isEmpty()) {
			throw new IllegalStateException("<ExtensionManager> 扩展 id=" + id + " 没有配置 className："
					+ "extension.yaml 的 extensionFactory.extensions 每一项都必须写全限定类名。");
		}
		String trimmed = className.trim();
		Class<?> clazz;
		try {
			clazz = Class.forName(trimmed);
		} catch (ClassNotFoundException e) {
			throw new IllegalStateException("<ExtensionManager> 扩展 id=" + id + " 的类不存在: " + trimmed
					+ "（请检查 extension.yaml 里的全限定类名）", e);
		}
		Constructor<?> constructor;
		try {
			constructor = clazz.getDeclaredConstructor(int.class);
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException("<ExtensionManager> 扩展 id=" + id + " 的类 " + trimmed
					+ " 缺少可访问的 (int id) 构造器（扩展的构造签名由运行时约定为 (int)）。", e);
		}
		constructor.setAccessible(true);
		try {
			return (T) constructor.newInstance(id);
		} catch (InvocationTargetException e) {			Throwable cause = e.getCause() == null ? e : e.getCause();
			throw new IllegalStateException("<ExtensionManager> 创建扩展失败: id=" + id + " -> " + trimmed
					+ "。根因: " + cause, cause);
		}
	}

}