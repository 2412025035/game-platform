package com.zyd.game.engine.util;

/**
 * 路径工具类，从系统属性获取配置文件路径。
 */
public class PathHelper {
	
	public static String getPathFromSystemProperty(String key) {
		return getPathFromSystemProperty(key, null);
	}

	public static String getPathFromSystemProperty(String key, String defaultValue) {
		return System.getProperty(key, defaultValue);
	}

}