package com.zyd.game.gameserver.event.user;

import com.zyd.game.gameserver.event.CommonSynEvent;
import com.zyd.game.gameserver.user.User;

/**
 * <b>登录成功事件</b>：在会话已绑定 {@code User}、位置已登记之后同步派发。
 *
 * <p><b>为什么带这么多快照字段</b>：订阅方常常只需要其中一两项（登录方式、是否重连、当日登录次数），
 * 事件里直接给出避免它们回头去查 {@code UserData} —— 那会在登录链上加一次库读，
 * 而登录高峰时每次多余查询都会变成可见的延迟。
 *
 * <p><b>同步分发</b>：订阅方跑在登录的会话 lane 上。慢操作要自己投递出去，
 * 否则会把这条会话的后续命令一起拖住。
 */
public class UserLoginEvent extends CommonSynEvent {

	public final long loginTimeMS;
	public final boolean reconnect;
	public final String clientVersion;
	public final String deviceInfo;
	public final String os;
	public final int dailyLoginCount;

	public UserLoginEvent(User user, long loginTimeMS, boolean reconnect, String clientVersion, String deviceInfo, String os, int dailyLoginCount) {
		super(user);
		this.loginTimeMS = loginTimeMS;
		this.reconnect = reconnect;
		this.clientVersion = clientVersion;
		this.deviceInfo = deviceInfo;
		this.os = os;
		this.dailyLoginCount = dailyLoginCount;
	}
}
