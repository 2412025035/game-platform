package com.zyd.game.gameserver.config;

/**
 * 布尔配置读取的薄封装（保留原类名以免调用方改动；当前模块内没有调用点）。
 *
 * <p>实现改成读应用侧 {@link AppConfig}：外部引擎的静态门面在自有引擎下不可用，
 * 见 {@link AppConfig} 的类注释。语义与原来一致（空值/缺键用默认值）。
 */
public class ServerEngineConfig {

	public static boolean getBooleanValue(String key, boolean defaultValue) {
		return AppConfig.getBoolean(key, defaultValue);
	}
	
}
