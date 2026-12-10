package com.zyd.game.gameserver.constant;

public class ObjectStorageKeys {

	public static String buildKey(String format, Object... args) {
		return String.format(format, args);
	}

}
