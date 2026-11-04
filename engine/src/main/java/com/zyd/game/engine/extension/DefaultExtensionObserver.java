package com.zyd.game.engine.extension;
import com.zyd.game.engine.api.extension.ExtensionObserver;

/**
 * 默认的扩展观察者实现（空操作）。
 * <p>
 * 当配置中未指定自定义的 ExtensionObserver 类名时使用此默认实现，
 * 所有回调方法均为空，不执行任何逻辑。
 */
public class DefaultExtensionObserver extends ExtensionObserver {

	@Override
	public void _beforeExtensionsInit() {
	}

	@Override
	public void _affterExtensionsInit() {
	}

	@Override
	public void _beforeExtensionsDestroy() {
	}

	@Override
	public void _afterExtensionsDestroy() {
	}

}