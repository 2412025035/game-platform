package com.zyd.game.gameserver.constant;

public class DbCounterKeys {

	public static String buildKey(String format, Object... args) {
		return String.format(format, args);
	}
}
