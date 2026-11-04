package com.zyd.game.engine.api.extension;

import com.zyd.game.engine.api.log.EngineLogger;

/**
 * 扩展观察者抽象基类。我留这几个钩子，是为了让"扩展初始化前后"也能被业务观测到。
 * <p>
 * 生命周期回调顺序：
 * <ol>
 *   <li>beforeExtensionsInit() - 所有 Extension 初始化前</li>
 *   <li>各 Extension.init() - 依次初始化</li>
 *   <li>affterExtensionsInit() - 所有 Extension 初始化后</li>
 *   <li>beforeExtensionsDestroy() - 所有 Extension 销毁前</li>
 *   <li>各 Extension.destroy() - 逆序销毁</li>
 *   <li>afterExtensionsDestroy() - 所有 Extension 销毁后</li>
 * </ol>
 *
 * @see com.zyd.game.engine.api.extension.Extension
 */
public abstract class ExtensionObserver {

	final public void beforeExtensionsInit() {
		EngineLogger.defaultLog.info("<ExtensionObserver> before extensions init.");
		_beforeExtensionsInit();
	}

	final public void affterExtensionsInit() {
		EngineLogger.defaultLog.info("<ExtensionObserver> after extensions init.");
		_affterExtensionsInit();
	}

	final public void beforeExtensionsDestroy() {
		EngineLogger.defaultLog.info("<ExtensionObserver> before extensions destroy.");
		_beforeExtensionsDestroy();
	}

	final public void afterExtensionsDestroy() {
		EngineLogger.defaultLog.info("<ExtensionObserver> after extensions destroy.");
		_afterExtensionsDestroy();
	}

	abstract public void _beforeExtensionsInit();

	abstract public void _affterExtensionsInit();

	abstract public void _beforeExtensionsDestroy();

	abstract public void _afterExtensionsDestroy();
}