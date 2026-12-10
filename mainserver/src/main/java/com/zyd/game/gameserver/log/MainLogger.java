package com.zyd.game.gameserver.log;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class MainLogger {

	private static final String packageName = MainLogger.class.getPackage().getName();
	public static final Logger defaultLog = LoggerFactory.getLogger(packageName + ".default");
	public static final Logger chatLog = LoggerFactory.getLogger(packageName + ".chat");
	public static final Logger behaviorLog = LoggerFactory.getLogger(packageName + ".behavior");
	public static final Logger battleLog = LoggerFactory.getLogger(packageName + ".battle");
	public static final Logger monitorLog = LoggerFactory.getLogger(packageName + ".monitor");
	public static final Logger statLog = LoggerFactory.getLogger(packageName + ".stat");
}
