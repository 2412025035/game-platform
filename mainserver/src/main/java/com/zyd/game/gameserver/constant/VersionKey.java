package com.zyd.game.gameserver.constant;

public class VersionKey {
	
	/** 基础物品 */
	public static final VersionKey MATERIAL = new VersionKey("m_%d");
	/** 武将队伍 */
	public static final VersionKey HERO_TEAM = new VersionKey("ht_%d");
	/** 主线副本 */
	public static final VersionKey MAIN_FB = new VersionKey("mainfb");
	/** 商店 */
	public static final VersionKey SHOP = new VersionKey("s_%d");
	/** 远征 */
	public static final VersionKey EXPEDITION = new VersionKey("yuanzhen");
	/** 竞技场 */
	public static final VersionKey ARENA = new VersionKey("arena_%s");
	/** 摇钱树 */
	public static final VersionKey CASH_COW = new VersionKey("cash_cow");
    /** 战神殿 */
    public static final VersionKey WAR_PALACE = new VersionKey("warpalace");
	/** 迷宫 */
	public static final VersionKey MAZE = new VersionKey("maze");

	private final String format;
	
	private VersionKey(String format) {
		this.format = format;
	}

	public String buildIdentifier(Object...args) {
		return String.format(format, args);
	}
	
	public String getKey() {
		return format;
	}

}
