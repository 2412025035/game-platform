package com.zyd.game.gameserver.config;

public class MSWorkspaceConfigInitial implements ConfigInitial {

	public static final MSWorkspaceConfigInitial instance = new MSWorkspaceConfigInitial();

	private long timeMillisOffsetGMT;

	private MSWorkspaceConfigInitial() {
	}

	@Override
	public void initial() {
		String strTimeMillisOffsetGMT = AppConfig.get("TimeMillisOffsetGMT");
		this.timeMillisOffsetGMT = strTimeMillisOffsetGMT != null && !strTimeMillisOffsetGMT.trim().isEmpty() ? Long.parseLong(strTimeMillisOffsetGMT.trim())
				: 8 * 60 * 60 * 1000L;
	}

	@Override
	public void destory() {
	}

	public long getTimeMillisOffsetGMT() {
		return timeMillisOffsetGMT;
	}
}
