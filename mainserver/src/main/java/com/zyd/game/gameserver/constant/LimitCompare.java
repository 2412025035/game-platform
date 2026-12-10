package com.zyd.game.gameserver.constant;

public enum LimitCompare {

	LESS_THAN("小于"),
	EQUALS("等于"),
	LESS_THAN_OR_EQUALS("小于等于"),
	BIGGER_THAN("大于"),
	BIGGER_THAN_OR_EQUALS("大于等于"),

	;

	private final String name;

	private LimitCompare(String name) {
		this.name = name;
	}

	public static LimitCompare getLimitCompare(String str) {
		for (LimitCompare limitCompare : LimitCompare.values()) {
			if (limitCompare.name.equalsIgnoreCase(str)) {
				return limitCompare;
			}
		}
		throw new IllegalArgumentException(String.format("<LimitCompare> limit compare not exist! str:%s", str));
	}

	@SuppressWarnings({ "rawtypes", "unchecked" })
	public boolean check(Object o1, Object o2) {
		int r = ((Comparable) o1).compareTo(o2);
		switch (this) {
		case LESS_THAN:
			return r < 0;
		case BIGGER_THAN:
			return r > 0;
		case EQUALS:
			return r == 0;
		case LESS_THAN_OR_EQUALS:
			return r <= 0;
		case BIGGER_THAN_OR_EQUALS:
			return r >= 0;
		default:
			return false;
		}
	}
}
