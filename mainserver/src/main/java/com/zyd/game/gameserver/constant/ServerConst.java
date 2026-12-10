package com.zyd.game.gameserver.constant;

import com.zyd.game.base.util.Dates;

import java.util.Date;

public class ServerConst {
	
	public static final Date FOREVER_DATE = Dates.parseYMD("3016-04-01");
	public static final long FOREVER_MS = FOREVER_DATE.getTime();
	public static final String MS_RMI_HOST_KEY_NAME = "RMIHost";
	public static final String MS_RMI_PORT_KEY_NAME = "RMIPort";

}
