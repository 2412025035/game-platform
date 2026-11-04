package com.zyd.game.engine.extension;

import java.lang.reflect.Constructor;
import java.util.EnumMap;

import com.zyd.game.engine.core.ListCommand;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.extension.ExtensionObserver;
import com.zyd.game.engine.api.log.EngineLogger;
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
		//Map<Integer, Extension> tmpMap = new HashMap<>(config.extensionConfigList.size());
		for (ExtensionConfig extensionConfig : config.extensionConfigList) {
			try {
				Extension extension = createExtensionInstance(extensionConfig.className, extensionConfig.id);
				extension.setServerContext(server);
				addCommand(extension);
				//tmpMap.put(extension.id, extension);
			} catch (Throwable t) {
				EngineLogger.defaultLog.error("<ExtensionManager> create extension(id:{}) error.", extensionConfig.id, t);
			}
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

	@SuppressWarnings("unchecked")
	private static <T> T createExtensionInstance(String className, int id) throws Throwable {
		Class<?> clazz = Class.forName(className);
		Constructor<?> constructor = clazz.getDeclaredConstructor(int.class);
		constructor.setAccessible(true);
		return (T) constructor.newInstance(id);
	}

}