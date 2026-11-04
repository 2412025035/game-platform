package com.zyd.game.engine.util;

import java.lang.management.ManagementFactory;

/**
 * 运行时工具类，获取当前JVM进程ID和名称。
 */
public class RuntimeUtil {

	public static int getProcessId() {
		String name = ManagementFactory.getRuntimeMXBean().getName();
		return Integer.parseInt(name.split("@")[0]);
	}

	public static String getJVMName() {
		return ManagementFactory.getRuntimeMXBean().getName();
	}
}